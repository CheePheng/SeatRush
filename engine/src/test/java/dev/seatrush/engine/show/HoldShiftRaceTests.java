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
import java.util.function.Function;

import dev.seatrush.engine.payments.PaymentAnswer;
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
 * Statements that move the visitor's hold's end, racing with what ends the hold in memory (D19, 6.1;
 * added after M5's second review, whose {@code ReviewAwayPushAtHoldEndTests} has the away's push and the
 * conductor). The guarantee is the one that test checks: the end the show keeps in memory is the end
 * the database has, so a visitor whose seat the database holds for them is shown holding it.
 *
 * <p>The other paths, each failing on the code before that review's fix:
 * <ul>
 * <li>A hold made while away is pushed like the away's. Its push's statement runs, then show time passes
 * the hold's own end before the pushed end is in memory, and the conductor looks.</li>
 * <li>A pay request finds the hold run out while the away's push, or the visitor's extension, has read
 * show time 1 ms before the hold's end and waits for the seat's row: the statement then moves the end on
 * in the database after the pay request answered {@code hold_expired}. The extension's case was there
 * from M4.</li>
 * </ul>
 *
 * <p>How the orders are made, on a wall clock moved by hand (two seats, no bots, the doors at 500 ms,
 * holds of 20 s, the shipped pause of 3 minutes): a stand-in seat service holds the first test's push
 * back after its statement; in the other two a transaction of the test's keeps seat 1's row locked
 * ({@code FOR UPDATE}), so that the statement waits for it, as it would for a connection or another
 * transaction's lock.
 */
@ShowTest
class HoldShiftRaceTests {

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
	void aHoldMadeWhileAwayKeepsItsPushedEndWhenShowTimePassesItsOwnEndDuringThePush() throws Exception {
		CountDownLatch pushedInTheDatabase = new CountDownLatch(1);
		CountDownLatch goOn = new CountDownLatch(1);
		SeatService seats = new SeatService(this.jdbc, this.transactions, this.openShows) {

			@Override
			public OptionalLong pushHold(ShowSeats show, UUID buyerId, UUID holdId, long shiftMs) {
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
		ShowService shows = shows(seats);
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = shows.create(31, SETTINGS, wall);
		try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
			try {
				wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
				LiveShowTests.await(show, (view) -> view.phase().equals("turn"));
				long pauseLeft = show.away(show.visitorId());
				CompletableFuture<HoldOutcome> hold = CompletableFuture.supplyAsync(() -> show.hold(1, false), threads);
				assertThat(pushedInTheDatabase.await(10, TimeUnit.SECONDS)).as("the push's statement ran").isTrue();
				long ownEnd = show.view(show.visitorId()).heldUntilMs();
				// Show time passes the hold's own end before the pushed end is in memory; the conductor looks.
				stepTo(wall, show, ownEnd + 1_000);
				goOn.countDown();
				HoldOutcome.Held held = (HoldOutcome.Held) hold.get(10, TimeUnit.SECONDS);
				stepTo(wall, show, show.clock().nowMs() + 200);
				BuyerView after = show.view(show.visitorId());
				long inTheDatabase = heldUntil(show, held.holdId());
				String seat = seatStatus(show, 1);
				System.out.println("hold shift race, a hold made while away: held until " + held.heldUntilMs()
						+ ", pushed by " + pauseLeft + " ms to " + inTheDatabase + " in the database; at "
						+ after.showTimeMs() + " ms: phase " + after.phase() + ", holdId " + after.holdId()
						+ ", held until in memory " + after.heldUntilMs() + "; seat 1 " + seat);

				assertThat(held.heldUntilMs()).isEqualTo(ownEnd);
				assertThat(inTheDatabase).as("the push").isEqualTo(ownEnd + pauseLeft);
				assertThat(seat).isEqualTo("HELD");
				assertVisitorHolds(after, held.holdId(), inTheDatabase);
			}
			finally {
				goOn.countDown();
			}
		}
		finally {
			end(show);
			shows.destroy();
		}
	}

	@Test
	void aPayRequestThatFindsTheHoldRunOutWhileTheAwaysPushWaitsLeavesTheHoldItPushed() throws Exception {
		payRequestDuringAShift(32, (show) -> show.away(show.visitorId()), "the away's push",
				(held, shifted) -> held.heldUntilMs() + (Long) shifted);
	}

	@Test
	void aPayRequestThatFindsTheHoldRunOutWhileAnExtensionWaitsLeavesTheHoldItExtended() throws Exception {
		payRequestDuringAShift(33, (show) -> show.extendHold(show.view(show.visitorId()).holdId()), "the extension",
				(held, shifted) -> held.heldUntilMs() + SETTINGS.timers().holdMs());
	}

	/** The end the shift gives the hold in the database, from the hold and what the shift answered. */
	private interface ShiftedEnd {

		long of(HoldOutcome.Held held, Object shifted);

	}

	/**
	 * The visitor holds seat 1 until its 1 ms left; then {@code shift} reads show time and waits for the
	 * seat's row; show time passes the hold's end; a pay request answers {@code hold_expired}; then the
	 * row is let go and the shift's statement moves the end on. The show must keep the end the database
	 * has.
	 */
	private void payRequestDuringAShift(long seed, Function<LiveShow, Object> shift, String what, ShiftedEnd shiftedEnd)
			throws Exception {
		ShowService shows = shows(new SeatService(this.jdbc, this.transactions, this.openShows));
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = shows.create(seed, SETTINGS, wall);
		CountDownLatch letGo = new CountDownLatch(1);
		try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
			try {
				wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
				LiveShowTests.await(show, (view) -> view.phase().equals("turn"));
				HoldOutcome.Held held = (HoldOutcome.Held) show.hold(1, false);
				stepTo(wall, show, held.heldUntilMs() - 1);

				CountDownLatch locked = new CountDownLatch(1);
				CompletableFuture<Void> rowLock = CompletableFuture
					.runAsync(() -> this.transactions.executeWithoutResult((status) -> {
						this.jdbc.sql("SELECT seat_id FROM seats WHERE show_id = :showId AND seat_id = 1 FOR UPDATE")
							.param("showId", show.id())
							.query(Integer.class)
							.single();
						locked.countDown();
						try {
							letGo.await(30, TimeUnit.SECONDS);
						}
						catch (InterruptedException ex) {
							Thread.currentThread().interrupt();
						}
					}), threads);
				assertThat(locked.await(10, TimeUnit.SECONDS)).as("the test's transaction locked seat 1").isTrue();
				CompletableFuture<Object> shifted = CompletableFuture.supplyAsync(() -> shift.apply(show), threads);
				awaitAStatementWaitingForTheRow();
				// Show time passes the hold's end while the statement waits; the conductor looks.
				stepTo(wall, show, held.heldUntilMs() + 1_000);
				PaymentAnswer answer = CompletableFuture
					.supplyAsync(() -> show.pay(UUID.randomUUID().toString(), held.holdId(), SETTINGS.priceCoins()),
							threads)
					.get(10, TimeUnit.SECONDS);
				BuyerView afterPay = show.view(show.visitorId());
				letGo.countDown();
				rowLock.get(10, TimeUnit.SECONDS);
				Object result = shifted.get(10, TimeUnit.SECONDS);
				// The conductor looks again, with the statement's end in memory.
				stepTo(wall, show, show.clock().nowMs() + 200);
				BuyerView after = show.view(show.visitorId());
				long inTheDatabase = heldUntil(show, held.holdId());
				String seat = seatStatus(show, 1);
				System.out.println("hold shift race, a pay request during " + what + ": held until "
						+ held.heldUntilMs() + "; the pay request at " + afterPay.showTimeMs() + " ms: "
						+ answer.status() + " " + answer.body() + ", then phase " + afterPay.phase() + "; " + what + ": "
						+ result + "; at " + after.showTimeMs() + " ms: phase " + after.phase() + ", holdId "
						+ after.holdId() + ", held until in memory " + after.heldUntilMs() + "; seat 1 " + seat
						+ " in the database until " + inTheDatabase);

				assertThat(answer.status()).as("the pay request found the hold run out").isEqualTo(409);
				assertThat(this.json.readTree(answer.body()).get("code").stringValue()).isEqualTo("hold_expired");
				assertThat(inTheDatabase).as(what + " in the database").isEqualTo(shiftedEnd.of(held, result));
				assertThat(seat).isEqualTo("HELD");
				assertVisitorHolds(after, held.holdId(), inTheDatabase);
			}
			finally {
				letGo.countDown();
			}
		}
		finally {
			end(show);
			shows.destroy();
		}
	}

	private static void assertVisitorHolds(BuyerView view, UUID holdId, long endInTheDatabase) {
		assertThat(view.phase()).as("the visitor, whose hold the database keeps until " + endInTheDatabase)
			.isEqualTo("held");
		assertThat(view.holdId()).isEqualTo(holdId);
		assertThat(view.heldUntilMs()).as("the hold's end in memory").isEqualTo(endInTheDatabase);
	}

	private ShowService shows(SeatService seats) {
		return new ShowService(seats, this.payments, this.store, this.check, this.openShows, SETTINGS, this.json,
				this.clock);
	}

	/** Waits until an update of a seat's hold waits for a row lock (the test's). */
	private void awaitAStatementWaitingForTheRow() throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (System.nanoTime() < deadline) {
			int waiting = this.jdbc.sql("""
					SELECT count(*) FROM pg_stat_activity
					 WHERE datname = current_database() AND wait_event_type = 'Lock'
					   AND query LIKE 'UPDATE seats%held_until_ms%'""").query(Integer.class).single();
			if (waiting > 0) {
				return;
			}
			Thread.sleep(10);
		}
		throw new AssertionError("No statement waited for seat 1's row");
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
			System.out.println("hold shift race: result " + show.result().get(60, TimeUnit.SECONDS).json());
		}
		catch (Exception ex) {
			System.out.println("hold shift race: the show did not end cleanly: " + ex);
		}
	}

}
