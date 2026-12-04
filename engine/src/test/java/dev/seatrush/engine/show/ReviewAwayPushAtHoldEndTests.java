package dev.seatrush.engine.show;

import java.time.Clock;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.ShowSeats;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of M5 (second review): the page goes away in the last moment of the visitor's hold. The away
 * pushes the hold's end in the database (the hold still had time left there), then, outside the show's
 * lock and with no {@code busy} mark on the visitor, writes the pushed end to memory. In between, the
 * conductor's {@code checkHttpHolds} reads the old end from memory, finds the time up, finds the hold
 * standing ({@code HOLD_STANDING} does not look at the end) and sends the visitor back to choosing. The
 * database keeps the seat held for the visitor for the whole pause (3 minutes); memory says they hold
 * nothing, so their new turn's holds are refused ({@code already_holding}) and nobody else can buy the
 * seat either.
 *
 * <p>The guarantee (D19, 6.1 "As built in M5"): the away pauses the hold, and the end the show keeps in
 * memory is the end the database has (as {@code ExtendWhileAwayTests} asserts for an extension). The
 * order is made with a stand-in seat service: the push's statement runs with 1 ms of the hold left, then
 * the away is held back while show time passes the old end and the conductor looks. The second test is
 * the control: the same away, let go before show time moves, keeps the hold (it passes); only the
 * conductor's look between the push's statement and its write to memory makes the first one fail.
 */
@ShowTest
class ReviewAwayPushAtHoldEndTests {

	private static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 2L), Map.entry("queue.doorsOpenAtMs", 500L),
			Map.entry("timers.holdMs", 20_000L), Map.entry("bots.count", 0L), Map.entry("bots.waitingAtDoors", 0L)));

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
	void aHoldPushedInTheDatabaseByTheAwayIsNotEndedInMemoryByTheConductor() throws Exception {
		awayInTheHoldsLastMillisecond(true);
	}

	/** The control: the same away, with the conductor's look after the away has written memory. Passes. */
	@Test
	void theSameAwayWithTheConductorLookingAfterItKeepsTheHold() throws Exception {
		awayInTheHoldsLastMillisecond(false);
	}

	private void awayInTheHoldsLastMillisecond(boolean conductorLooksDuringThePush) throws Exception {
		CountDownLatch pushedInTheDatabase = new CountDownLatch(1);
		CountDownLatch goOn = new CountDownLatch(1);
		long[] pushedAtShowTime = { -1 };
		SeatService seats = new SeatService(this.jdbc, this.transactions, this.openShows) {

			@Override
			public OptionalLong pushHold(ShowSeats show, UUID buyerId, UUID holdId, long shiftMs) {
				pushedAtShowTime[0] = show.clock().nowMs();
				OptionalLong until = super.pushHold(show, buyerId, holdId, shiftMs);
				pushedInTheDatabase.countDown();
				try {
					goOn.await(10, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				return until;
			}

		};
		ShowService shows = new ShowService(seats, this.payments, this.store, this.check, this.openShows, SETTINGS,
				this.json, this.clock);
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = shows.create(21, SETTINGS, wall);
		try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			LiveShowTests.await(show, (view) -> view.phase().equals("turn"));
			HoldOutcome.Held held = (HoldOutcome.Held) show.hold(1, false);
			// The page goes away 1 ms before the hold's end.
			stepTo(wall, show, held.heldUntilMs() - 1);
			BuyerView beforeAway = show.view(show.visitorId());

			CompletableFuture<Long> away = CompletableFuture.supplyAsync(() -> show.away(show.visitorId()), threads);
			assertThat(pushedInTheDatabase.await(10, TimeUnit.SECONDS)).as("the push's statement ran").isTrue();
			long pushedEnd = heldUntil(show, held.holdId());
			long pauseLeft;
			if (conductorLooksDuringThePush) {
				// Show time passes the old end before the away writes the pushed end to memory; the conductor looks.
				stepTo(wall, show, held.heldUntilMs() + 1_000);
				goOn.countDown();
				pauseLeft = away.get(10, TimeUnit.SECONDS);
			}
			else {
				goOn.countDown();
				pauseLeft = away.get(10, TimeUnit.SECONDS);
				stepTo(wall, show, held.heldUntilMs() + 1_000);
			}
			BuyerView afterAway = show.view(show.visitorId());
			String seatAfterAway = seatStatus(show, 1);
			long endInTheDatabase = heldUntil(show, held.holdId());

			// Back: the first poll, then the visitor tries the other seat.
			show.polled(show.visitorId());
			BuyerView back = show.view(show.visitorId());
			HoldOutcome otherSeat = back.phase().equals("turn") ? show.hold(2, false) : null;
			System.out.println("review away push at hold end (the conductor looks "
					+ (conductorLooksDuringThePush ? "during" : "after") + " the push): held until " + held.heldUntilMs() + "; away at "
					+ beforeAway.showTimeMs() + " ms (phase " + beforeAway.phase() + ", " + (held.heldUntilMs() - beforeAway.showTimeMs())
					+ " ms left); the push's statement at " + pushedAtShowTime[0] + " ms: database end " + pushedEnd + " (pause left "
					+ pauseLeft + "); after the away at " + afterAway.showTimeMs() + " ms: phase " + afterAway.phase() + ", holdId "
					+ afterAway.holdId() + ", held until in memory " + afterAway.heldUntilMs() + ", paused " + afterAway.paused()
					+ "; seat 1 " + seatAfterAway + " in the database until " + endInTheDatabase + "; back at " + back.showTimeMs()
					+ " ms: phase " + back.phase() + ", holdId " + back.holdId() + "; a hold on seat 2: " + otherSeat);

			assertThat(pushedEnd).as("the database pushed the hold (it had time left)").isEqualTo(held.heldUntilMs() + pauseLeft);
			assertThat(seatAfterAway).isEqualTo("HELD");
			assertThat(afterAway.phase()).as("the visitor, whose hold the database keeps until " + endInTheDatabase)
				.isEqualTo("held");
			assertThat(afterAway.holdId()).isEqualTo(held.holdId());
			assertThat(afterAway.heldUntilMs()).as("the hold's end in memory").isEqualTo(endInTheDatabase);
		}
		finally {
			goOn.countDown();
			end(show);
			shows.destroy();
		}
	}

	private long heldUntil(LiveShow show, UUID holdId) {
		Long until = this.jdbc.sql("SELECT held_until_ms FROM seats WHERE show_id = :showId AND hold_id = :holdId")
			.param("showId", show.id())
			.param("holdId", holdId)
			.query(Long.class)
			.optional()
			.orElse(null);
		return (until != null) ? until : -1;
	}

	private String seatStatus(LiveShow show, int seatId) {
		return this.jdbc.sql("SELECT status FROM seats WHERE show_id = :showId AND seat_id = :seatId")
			.param("showId", show.id())
			.param("seatId", seatId)
			.query(String.class)
			.single();
	}

	/** Moves show time on in steps of at most 1 s, giving the show's threads a moment after each. */
	private static void stepTo(ManualWallClock wall, LiveShow show, long showTimeMs) throws InterruptedException {
		while (show.clock().nowMs() < showTimeMs) {
			wall.advanceMs(Math.min(1_000, showTimeMs - show.clock().nowMs()));
			Thread.sleep(30);
		}
		Thread.sleep(200);
	}

	/** Ends the show: the visitor leaves. */
	private static void end(LiveShow show) {
		show.leave(show.visitorId());
		try {
			System.out.println("review away push at hold end: result " + show.result().get(60, TimeUnit.SECONDS).json());
		}
		catch (Exception ex) {
			System.out.println("review away push at hold end: the show did not end cleanly: " + ex);
		}
	}

}
