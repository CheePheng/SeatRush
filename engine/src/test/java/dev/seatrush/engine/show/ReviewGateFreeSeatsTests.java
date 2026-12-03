package dev.seatrush.engine.show;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.SeatCounts;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.ShowSeats;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Second review of M4. The gate admits only while free seats outnumber the buyers choosing (D17,
 * 6.2: "Fresh counts are what keep the gate from letting in more buyers than seats"). The conductor
 * reads the seat counts from the database, then, under the show's lock, compares them with the
 * buyers choosing now. A hold that commits between the two, by a buyer who was choosing, takes a free
 * seat the stale count still has, and its buyer has already left {@code choosing}: the comparison is
 * then off by one, and the gate lets in a buyer for whom no seat is free.
 *
 * <p>One seat; the visitor first in the queue, one bot second (it thinks for ever, so it never
 * acts). The visitor is admitted at the doors (one seat free, nobody choosing), so the gate then
 * waits: one seat, one buyer choosing. At the gate's next look that reads the counts, the visitor's
 * hold of the seat commits just after the read (a seat service whose count read runs the hold once,
 * to place the commit in that window). Seat 1 is then held, with 2:00 left, and nothing is free.
 */
@ShowTest
class ReviewGateFreeSeatsTests {

	static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 1L), Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("bots.count", 1L),
			Map.entry("bots.waitingAtDoors", 1L), Map.entry("bots.thinkMinMs", 600_000L),
			Map.entry("bots.thinkMaxMs", 600_000L), Map.entry("bots.stagedPaymentsPer100", 0L)));

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private TransactionTemplate transactions;

	@Autowired
	private OpenShows openShows;

	@Autowired
	private PaymentService payments;

	@Autowired
	private ShowStore store;

	@Autowired
	private ShowCheck check;

	@Autowired
	private JsonMapper json;

	@Autowired
	private Clock clock;

	@Test
	void theGateLetsNobodyInWhileNoSeatIsFreeForThem() throws Exception {
		HookedSeats seats = new HookedSeats(this.jdbc, this.transactions, this.openShows);
		ShowService shows = new ShowService(seats, this.payments, this.store, this.check, this.openShows, SETTINGS,
				this.json, this.clock);
		ManualWallClock wall = new ManualWallClock();
		try {
			LiveShow show = shows.create(visitorFirst(), SETTINGS, wall);
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			BuyerView turn = await(show, (view) -> view.phase().equals("turn"));
			assertThat(turn.place()).isEqualTo(1);
			assertThat(turn.choosing()).isEqualTo(1);
			assertThat(turn.waiting()).isEqualTo(1);

			AtomicReference<@Nullable HoldOutcome> visitorsHold = new AtomicReference<>();
			AtomicReference<@Nullable SeatCounts> countsRead = new AtomicReference<>();
			CountDownLatch hooked = new CountDownLatch(1);
			seats.afterNextCountsRead((read) -> {
				countsRead.set(read);
				visitorsHold.set(show.hold(1, false));
				hooked.countDown();
			});
			stepTo(wall, show, 700);
			assertThat(hooked.await(10, TimeUnit.SECONDS)).as("the gate read the seat counts").isTrue();
			// Give the conductor's look time to finish (the admission is written in it).
			stepTo(wall, show, 800);
			Thread.sleep(300);

			List<Map<String, Object>> bot = this.jdbc.sql("""
					SELECT place, admission_seq, admitted_at_ms FROM buyers
					 WHERE show_id = :showId AND kind = 'BOT'""")
				.param("showId", show.id())
				.query()
				.listOfRows();
			long free = this.jdbc.sql("""
					SELECT count(*) FROM seats WHERE show_id = :showId
					   AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now))""")
				.param("showId", show.id())
				.param("now", show.clock().nowMs())
				.query(Long.class)
				.single();
			BuyerView after = show.view(show.visitorId());
			System.out.println("review 2 of M4, gate and free seats: the counts the gate read " + countsRead.get()
					+ "; the visitor's hold, committed just after that read: " + visitorsHold.get() + "; at "
					+ after.showTimeMs() + " ms: free seats (a run-out hold counts) " + free + ", the bot's row " + bot
					+ ", buyers choosing " + after.choosing() + ", waiting " + after.waiting());
			assertThat(visitorsHold.get()).isInstanceOf(HoldOutcome.Held.class);
			assertThat(free).isZero();
			assertThat(bot).hasSize(1);
			assertThat(bot.getFirst().get("admission_seq")).as("the bot's admission while no seat was free for it")
				.isNull();
		}
		finally {
			shows.destroy();
		}
	}

	/** A seed whose shuffle puts the visitor first and the bot second (LiveShow's first split stream). */
	private static long visitorFirst() {
		long seed = 1;
		while (new SplittableRandom(seed).split().nextInt(2) != 1) {
			seed++;
		}
		return seed;
	}

	/** Moves show time on in steps of 50 ms, giving the conductor a moment after each, as real time would. */
	private static void stepTo(ManualWallClock wall, LiveShow show, long showTimeMs) throws InterruptedException {
		while (show.clock().nowMs() < showTimeMs) {
			wall.advanceMs(Math.min(50, showTimeMs - show.clock().nowMs()));
			Thread.sleep(30);
		}
	}

	private static BuyerView await(LiveShow show, Predicate<BuyerView> until) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (true) {
			BuyerView view = show.view(show.visitorId());
			if (until.test(view)) {
				return view;
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("The visitor's view never got there: " + view);
			}
			Thread.sleep(10);
		}
	}

	/** The engine's seat service, whose count read can run an action once, just after the read. */
	static final class HookedSeats extends SeatService {

		interface AfterRead {

			void run(SeatCounts read);

		}

		private final AtomicReference<@Nullable AfterRead> afterNextRead = new AtomicReference<>();

		HookedSeats(JdbcClient jdbc, TransactionTemplate transactions, OpenShows openShows) {
			super(jdbc, transactions, openShows);
		}

		void afterNextCountsRead(AfterRead action) {
			this.afterNextRead.set(action);
		}

		@Override
		public SeatCounts counts(ShowSeats show, long nowMs) {
			SeatCounts read = super.counts(show, nowMs);
			AfterRead action = this.afterNextRead.getAndSet(null);
			if (action != null) {
				action.run(read);
			}
			return read;
		}

	}

}
