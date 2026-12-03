package dev.seatrush.engine.show;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.OpenShows;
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
 * The bots' stop and the buyers it passes over (ARCHITECTURE.md 6.1, D21; added after M4's second
 * review). At 3:00 after the doors open the bots stop: the bots still queued leave, and so do the bots
 * choosing, except a bot whose hold is running, which the stop passes over; the visitor stays, queued
 * or choosing, and is admitted in turn.
 *
 * <p>On a wall clock moved by hand, the bots stopping 2 s of wall time after the doors open: two
 * seats; one visitor and two bots in the waiting room (each bot thinks 100 ms; payments not staged; a
 * new seat snapshot at every look). One bot's hold is held up before it reaches the database (a seat
 * service whose hold, for that bot, waits for the test), across the stop.
 */
@ShowTest
class BotsStopTests {

	static final ShowSettings SETTINGS = settings(40);

	/** One buyer choosing at a time: a bot is admitted only once the one before it holds a seat. */
	static final ShowSettings ONE_CHOOSING = settings(1);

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

	/**
	 * The visitor first, the bots second and third. The visitor and the second bot are admitted (two
	 * seats, then one buyer choosing); the third waits (two seats, two choosing). The second bot asks for
	 * a seat and its hold is held up; meanwhile the visitor holds that seat. The bots stop, and the bot's
	 * hold goes on: the seat is taken. The show must then end the bot's turn as the stop would have
	 * ({@code stopped}). It left the bot choosing after its thread had ended, so the gate counted it
	 * (against the choosing cap, and the free seats a visitor still queued is admitted on) until its turn
	 * ran out, and its outcome was then {@code turn_lost}.
	 */
	@Test
	void aBotWhoseHoldRanAcrossTheStopAndFailedLeavesAsTheStopSays() throws Exception {
		HeldUpHold seats = new HeldUpHold(this.jdbc, this.transactions, this.openShows);
		ShowService shows = new ShowService(seats, this.payments, this.store, this.check, this.openShows, SETTINGS,
				this.json, this.clock);
		ManualWallClock wall = new ManualWallClock();
		try {
			LiveShow show = shows.create(GateChoosingTests.visitorAt(1, 3), SETTINGS, wall);
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			UUID bot = buyerAt(show, 2);
			seats.holdUp = bot;
			BuyerView turn = GateChoosingTests.await(show, (view) -> view.phase().equals("turn"));
			assertThat(turn.place()).isEqualTo(1);
			// The bot is admitted at the gate's next token, thinks 100 ms and asks for a seat.
			stepUntilHeldUp(wall, show, seats);
			int seat = seats.seat;
			HoldOutcome visitorsHold = show.hold(seat, false);
			assertThat(visitorsHold).isInstanceOf(HoldOutcome.Held.class);
			BuyerView beforeStop = show.view(show.visitorId());

			stepUntilTheBotsStop(wall, show);
			BuyerView atStop = show.view(bot);
			seats.letGo();
			BuyerView botAfter = awaitDone(show, bot, Duration.ofSeconds(5));
			BuyerView visitorAfter = show.view(show.visitorId());
			System.out.println("bots' stop: the bot's hold on seat " + seat + " held up; the visitor held it: "
					+ visitorsHold + "; before the stop (" + beforeStop.showTimeMs() + " ms): buyers choosing "
					+ beforeStop.choosing() + ", waiting " + beforeStop.waiting() + "; at the stop ("
					+ atStop.showTimeMs() + " ms): the bot " + atStop.phase() + "; once its hold returned: the bot "
					+ botAfter.phase() + ", outcome " + botAfter.outcome() + "; buyers choosing " + visitorAfter.choosing());
			assertThat(beforeStop.choosing()).isEqualTo(1);
			assertThat(beforeStop.waiting()).isEqualTo(1);
			assertThat(atStop.phase()).as("the bot at the stop, its hold running").isEqualTo("turn");
			assertThat(botAfter.phase()).as("the bot once its hold failed after the stop").isEqualTo("done");
			assertThat(botAfter.outcome()).isEqualTo("stopped");
			assertThat(visitorAfter.choosing()).as("buyers choosing, as the gate counts them").isZero();

			// The show ends (the visitor's hold, then their turn, run out); the bot's outcome as written.
			for (int round = 0; round < 5 && !show.result().isDone(); round++) {
				wall.advanceMs(200_000);
				Thread.sleep(500);
			}
			System.out.println("bots' stop: result " + show.result().get(60, TimeUnit.SECONDS).json());
			String written = this.jdbc.sql("SELECT outcome FROM buyers WHERE show_id = :showId AND id = :id")
				.param("showId", show.id())
				.param("id", bot)
				.query(String.class)
				.single();
			System.out.println("bots' stop: the bot's outcome written at the end: " + written);
			assertThat(written).isEqualTo("stopped");
		}
		finally {
			seats.letGo();
			shows.destroy();
		}
	}

	/**
	 * After the 3:00 stop the visitor stays in the queue, and a payment still running then can sell the
	 * last seat. No seat can be free for the visitor after that, so they are done ({@code sold_out}), as
	 * at a sell-out before the stop, and the show ends. Before, the gate never let them in, and nothing
	 * ended their wait but the show's 30-minute ceiling.
	 *
	 * <p>The bots first and second, the visitor third, one buyer choosing at a time. The first bot is
	 * admitted at the doors, holds a seat and buys it; the second is admitted once the first holds its
	 * seat, so its snapshot (read at every look) has only the seat left, and it asks for that one. Its
	 * hold is held up across the stop; then it goes on, and the bot buys that seat too.
	 */
	@Test
	void aSellOutAfterTheStopEndsTheVisitorsWaitInTheQueue() throws Exception {
		HeldUpHold seats = new HeldUpHold(this.jdbc, this.transactions, this.openShows);
		ShowService shows = new ShowService(seats, this.payments, this.store, this.check, this.openShows, ONE_CHOOSING,
				this.json, this.clock);
		ManualWallClock wall = new ManualWallClock();
		try {
			LiveShow show = shows.create(GateChoosingTests.visitorAt(3, 3), ONE_CHOOSING, wall);
			wall.advanceMs(ONE_CHOOSING.queue().doorsOpenAtMs());
			UUID first = buyerAt(show, 1);
			seats.holdUp = buyerAt(show, 2);
			stepUntilHeldUp(wall, show, seats);
			// The first bot's payment, not staged, is answered at once (show time does not matter to it).
			awaitSold(show, 1);
			String firstBought = this.jdbc
				.sql("SELECT seat_id FROM seats WHERE show_id = :showId AND status = 'SOLD' AND sold_to = :buyerId")
				.param("showId", show.id())
				.param("buyerId", first)
				.query(String.class)
				.optional()
				.orElse("none");
			BuyerView beforeStop = show.view(show.visitorId());

			stepUntilTheBotsStop(wall, show);
			BuyerView atStop = show.view(show.visitorId());
			seats.letGo();
			awaitSold(show, 2);
			GateChoosingTests.stepTo(wall, show, show.clock().nowMs() + 500);
			boolean ended = awaitResult(show, Duration.ofSeconds(10));
			BuyerView after = show.view(show.visitorId());
			System.out.println("bots' stop, then the sell-out: the first bot bought seat " + firstBought
					+ ", the second asked for seat " + seats.seat + "; before the stop (" + beforeStop.showTimeMs()
					+ " ms): the visitor " + beforeStop.phase() + ", place " + beforeStop.place() + ", buyers choosing "
					+ beforeStop.choosing() + "; at the stop (" + atStop.showTimeMs() + " ms): the visitor "
					+ atStop.phase() + "; the held-up hold " + seats.outcome + "; once every seat was sold, at "
					+ after.showTimeMs() + " ms: the visitor " + after.phase() + ", outcome " + after.outcome()
					+ "; the show ended: " + ended
					+ (ended ? "; result " + show.result().get(1, TimeUnit.SECONDS).json() : ""));
			assertThat(beforeStop.phase()).isEqualTo("queue");
			assertThat(atStop.phase()).as("the visitor at the 3:00 stop").isEqualTo("queue");
			assertThat(seats.outcome).isInstanceOf(HoldOutcome.Held.class);
			assertThat(after.phase()).as("the visitor once every seat was sold").isEqualTo("done");
			assertThat(after.outcome()).isEqualTo("sold_out");
			assertThat(ended).as("the show ended").isTrue();
		}
		finally {
			seats.letGo();
			shows.destroy();
		}
	}

	/** The buyer at this place, once the doors have opened and the places are written. */
	private UUID buyerAt(LiveShow show, int place) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (true) {
			Optional<UUID> buyer = this.jdbc.sql("SELECT id FROM buyers WHERE show_id = :showId AND place = :place")
				.param("showId", show.id())
				.param("place", place)
				.query(UUID.class)
				.optional();
			if (buyer.isPresent()) {
				return buyer.get();
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("No buyer at place " + place);
			}
			Thread.sleep(10);
		}
	}

	private void awaitSold(LiveShow show, int sold) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (this.jdbc.sql("SELECT count(*) FROM seats WHERE show_id = :showId AND status = 'SOLD'")
			.param("showId", show.id())
			.query(Long.class)
			.single() < sold) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Fewer than " + sold + " seats sold at " + show.clock().nowMs() + " ms: seats "
						+ this.jdbc.sql("SELECT seat_id, status, held_by FROM seats WHERE show_id = :showId ORDER BY seat_id")
							.param("showId", show.id())
							.query()
							.listOfRows()
						+ "; buyers " + this.jdbc.sql("""
								SELECT id, kind, place, admission_seq FROM buyers WHERE show_id = :showId ORDER BY place""")
							.param("showId", show.id())
							.query()
							.listOfRows()
						+ "; the visitor " + show.view(show.visitorId()));
			}
			Thread.sleep(10);
		}
	}

	private static ShowSettings settings(long choosingCap) {
		return TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L), Map.entry("hall.seatsPerRow", 2L),
				Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("queue.choosingCap", choosingCap),
				Map.entry("bots.count", 2L), Map.entry("bots.waitingAtDoors", 2L), Map.entry("bots.thinkMinMs", 100L),
				Map.entry("bots.thinkMaxMs", 100L), Map.entry("bots.stagedPaymentsPer100", 0L),
				Map.entry("bots.snapshotEveryMs", 1L), Map.entry("bots.stopAfterWallMs", 2_000L)));
	}

	/**
	 * Moves show time on, 50 ms at a time, until the held-up hold has come (a bot's think starts when its
	 * thread resumes after its admission, which can be a step later than the admission's show time).
	 */
	private static void stepUntilHeldUp(ManualWallClock wall, LiveShow show, HeldUpHold seats)
			throws InterruptedException {
		long until = show.clock().nowMs() + 1_000;
		while (seats.entered.getCount() > 0 && show.clock().nowMs() < until) {
			GateChoosingTests.stepTo(wall, show, show.clock().nowMs() + 50);
		}
		assertThat(seats.entered.await(10, TimeUnit.SECONDS)).as("the bot's hold, held up").isTrue();
	}

	private static void stepUntilTheBotsStop(ManualWallClock wall, LiveShow show) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (!show.botsStopped()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("The bots never stopped");
			}
			GateChoosingTests.stepTo(wall, show, show.clock().nowMs() + 50);
		}
	}

	/** The buyer's view once they are done, or as it is after {@code within}. */
	private static BuyerView awaitDone(LiveShow show, UUID buyer, Duration within) throws InterruptedException {
		long deadline = System.nanoTime() + within.toNanos();
		while (true) {
			BuyerView view = show.view(buyer);
			if (view.phase().equals("done") || System.nanoTime() > deadline) {
				// A moment more, for the bot's thread to end after its hold returned.
				Thread.sleep(200);
				return show.view(buyer);
			}
			Thread.sleep(20);
		}
	}

	private static boolean awaitResult(LiveShow show, Duration within) throws InterruptedException {
		long deadline = System.nanoTime() + within.toNanos();
		while (!show.result().isDone()) {
			if (System.nanoTime() > deadline) {
				return false;
			}
			Thread.sleep(50);
		}
		return true;
	}

	/** The engine's seat service, whose hold for one buyer waits for the test before it runs, once. */
	static final class HeldUpHold extends SeatService {

		final CountDownLatch entered = new CountDownLatch(1);

		private final CountDownLatch letGo = new CountDownLatch(1);

		/** Whose hold waits: set by the test before that buyer asks for a seat. */
		volatile @Nullable UUID holdUp;

		/** The seat that buyer asked for. */
		volatile int seat;

		/** What that hold answered once it went on. */
		volatile @Nullable HoldOutcome outcome;

		HeldUpHold(JdbcClient jdbc, TransactionTemplate transactions, OpenShows openShows) {
			super(jdbc, transactions, openShows);
		}

		void letGo() {
			this.letGo.countDown();
		}

		@Override
		public HoldOutcome hold(ShowSeats show, UUID buyerId, int seatId, boolean fallback) {
			if (!buyerId.equals(this.holdUp) || this.entered.getCount() == 0) {
				return super.hold(show, buyerId, seatId, fallback);
			}
			this.seat = seatId;
			this.entered.countDown();
			try {
				this.letGo.await(30, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			HoldOutcome answered = super.hold(show, buyerId, seatId, fallback);
			this.outcome = answered;
			return answered;
		}

	}

}
