package dev.seatrush.engine.show;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.queue.ShowQueue;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.ReleaseOutcome;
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
 * The buyers the gate counts as choosing (ARCHITECTURE.md 6.2, D17; added after M4's second review).
 * The review's {@code ReviewGateFreeSeatsTests} shows a hold that commits between the gate's read of
 * the seats and its comparison: the gate now compares the counts with the buyers choosing as they were
 * before the read. This is the other way round: a release frees its seat when it commits, but its
 * buyer is back to choosing only once the release has returned to the show, so a read between the two
 * finds the seat free and its buyer not choosing. The gate counts a release that is running as a buyer
 * choosing.
 *
 * <p>On a wall clock moved by hand: one seat; the visitor first in the queue, one bot second (it
 * thinks for ever, so it never acts). The visitor is admitted at the doors and holds the seat, so the
 * gate waits: no seat is free. The visitor then lets the seat go, and the release is held up just
 * after its commit (a seat service whose release waits for the test once it has freed the seat).
 * Meanwhile the gate reads one free seat, and the only buyer who will choose is the visitor.
 */
@ShowTest
class GateChoosingTests {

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
	void aReleaseThatIsRunningCountsItsBuyerAsChoosing() throws Exception {
		HeldUpReleases seats = new HeldUpReleases(this.jdbc, this.transactions, this.openShows);
		ShowService shows = new ShowService(seats, this.payments, this.store, this.check, this.openShows, SETTINGS,
				this.json, this.clock);
		ManualWallClock wall = new ManualWallClock();
		try {
			LiveShow show = shows.create(visitorFirst(2), SETTINGS, wall);
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			BuyerView turn = await(show, (view) -> view.phase().equals("turn"));
			assertThat(turn.place()).isEqualTo(1);
			HoldOutcome hold = show.hold(1, false);
			assertThat(hold).isInstanceOf(HoldOutcome.Held.class);
			UUID holdId = ((HoldOutcome.Held) hold).holdId();
			stepTo(wall, show, 700);
			assertThat(botAdmission(show)).as("the bot, with the one seat held").isNull();

			// The visitor lets the seat go; the release commits, then waits for the test.
			AtomicReference<@Nullable ReleaseOutcome> released = new AtomicReference<>();
			Thread releasing = Thread.ofVirtual().start(() -> released.set(show.release(holdId)));
			assertThat(seats.committed.await(10, TimeUnit.SECONDS)).isTrue();
			String seatWhileReleasing = seat(show);
			stepTo(wall, show, 1_000);
			Thread.sleep(200);
			@Nullable Long admittedWhileReleasing = botAdmission(show);
			BuyerView whileReleasing = show.view(show.visitorId());

			seats.letGo();
			releasing.join(Duration.ofSeconds(10));
			BuyerView after = await(show, (view) -> view.phase().equals("turn"));
			stepTo(wall, show, 1_300);
			Thread.sleep(200);
			@Nullable Long admittedAfter = botAdmission(show);
			System.out.println("gate and choosing: while the visitor's release was held up after its commit (seat 1 "
					+ seatWhileReleasing + "), at " + whileReleasing.showTimeMs() + " ms: the visitor " + whileReleasing.phase()
					+ ", buyers choosing " + whileReleasing.choosing() + ", the bot's admission_seq " + admittedWhileReleasing
					+ "; the release then answered " + released.get() + "; at " + show.clock().nowMs()
					+ " ms: the visitor " + after.phase() + ", the bot's admission_seq " + admittedAfter);
			assertThat(seatWhileReleasing).isEqualTo("FREE");
			assertThat(admittedWhileReleasing).as("the bot's admission while the visitor's release ran").isNull();
			assertThat(released.get()).isInstanceOf(ReleaseOutcome.Released.class);
			assertThat(admittedAfter).as("the bot's admission with the visitor choosing the one seat").isNull();
		}
		finally {
			seats.letGo();
			shows.destroy();
		}
	}

	private @Nullable Long botAdmission(LiveShow show) {
		List<@Nullable Long> rows = this.jdbc
			.sql("SELECT admission_seq FROM buyers WHERE show_id = :showId AND kind = 'BOT'")
			.param("showId", show.id())
			.query((rs, row) -> {
				long seq = rs.getLong(1);
				return rs.wasNull() ? null : seq;
			})
			.list();
		assertThat(rows).hasSize(1);
		return rows.getFirst();
	}

	private String seat(LiveShow show) {
		return this.jdbc.sql("SELECT status FROM seats WHERE show_id = :showId AND seat_id = 1")
			.param("showId", show.id())
			.query(String.class)
			.single();
	}

	/** A seed whose shuffle puts the visitor first, of {@code buyers} in the waiting room. */
	static long visitorFirst(int buyers) {
		return visitorAt(1, buyers);
	}

	/**
	 * A seed whose shuffle gives the visitor this place, of {@code buyers} in the waiting room (the
	 * visitor enters first; LiveShow's first split stream shuffles, as ShowQueueTests checks).
	 */
	static long visitorAt(int place, int buyers) {
		for (long seed = 1;; seed++) {
			List<Integer> room = new ArrayList<>();
			for (int i = 0; i < buyers; i++) {
				room.add(i);
			}
			ShowQueue.shuffle(room, new SplittableRandom(seed).split());
			if (room.get(place - 1) == 0) {
				return seed;
			}
		}
	}

	/** Moves show time on in steps of 50 ms, giving the conductor a moment after each, as real time would. */
	static void stepTo(ManualWallClock wall, LiveShow show, long showTimeMs) throws InterruptedException {
		while (show.clock().nowMs() < showTimeMs) {
			wall.advanceMs(Math.min(50, showTimeMs - show.clock().nowMs()));
			Thread.sleep(30);
		}
	}

	static BuyerView await(LiveShow show, Predicate<BuyerView> until) throws InterruptedException {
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

	/** The engine's seat service, whose release, once it has freed the seat, waits for the test. */
	static final class HeldUpReleases extends SeatService {

		final CountDownLatch committed = new CountDownLatch(1);

		private final CountDownLatch letGo = new CountDownLatch(1);

		HeldUpReleases(JdbcClient jdbc, TransactionTemplate transactions, OpenShows openShows) {
			super(jdbc, transactions, openShows);
		}

		void letGo() {
			this.letGo.countDown();
		}

		@Override
		public ReleaseOutcome release(ShowSeats show, UUID buyerId, UUID holdId) {
			ReleaseOutcome outcome = super.release(show, buyerId, holdId);
			this.committed.countDown();
			try {
				this.letGo.await(30, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return outcome;
		}

	}

}
