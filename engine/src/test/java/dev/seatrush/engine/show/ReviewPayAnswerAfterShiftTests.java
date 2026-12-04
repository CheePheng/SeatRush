package dev.seatrush.engine.show;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import dev.seatrush.engine.payments.BankClient;
import dev.seatrush.engine.payments.IdempotencyStore;
import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.payments.PaymentRequest;
import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.payments.PaymentSettings;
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
 * Review of M5 (third review): the second half of the condition that the second review's fix put in
 * {@code LiveShow.afterPayment}. A pay request's {@code hold_expired} sends an HTTP buyer back to
 * choosing only when {@code busy == 0} and {@code now >= heldUntilMs}. {@code HoldShiftRaceTests} makes
 * the pay request answer while the away's push (or the extension) still waits for the seat's row, so
 * at {@code afterPayment} the visitor is still busy and the first half alone decides: a copy of the
 * engine without {@code now >= heldUntilMs} passes those tests.
 *
 * <p>This test makes the other order. The shift reads show time with 1 ms of the hold left and waits for
 * the seat's row (the test's transaction keeps it locked {@code FOR UPDATE}); show time passes the
 * hold's end; the pay request finds the hold run out ({@code LOCK_HOLD} needs time left, so it does not
 * wait for the row) and its answer is held back by a stand-in payment service before the show reads it;
 * the row is let go and the shift's end lands in the database and in memory (its busy mark ends); only
 * then does the show read the {@code hold_expired}. Nothing of the visitor's is running any more, so
 * only the end now in memory (the shifted one, still ahead) keeps the visitor holding the seat the
 * database holds for them. The guarantee (D19, 6.1 "As built in M5"): the end the show keeps in memory
 * is the end the database has, and a visitor whose seat the database holds for them is shown holding it.
 */
@ShowTest
class ReviewPayAnswerAfterShiftTests {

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
	private IdempotencyStore idempotency;

	@Autowired
	private BankClient bank;

	@Autowired
	private PaymentSettings paymentSettings;

	@Autowired
	private ShowStore store;

	@Autowired
	private ShowCheck check;

	@Autowired
	private JsonMapper json;

	@Autowired
	private Clock clock;

	@Test
	void aHoldExpiredReadAfterTheAwaysPushLandedLeavesTheVisitorHoldingThePushedHold() throws Exception {
		payAnswerReadAfterAShift(35, (show) -> show.away(show.visitorId()), "the away's push",
				(held, shifted) -> held.heldUntilMs() + (Long) shifted);
	}

	@Test
	void aHoldExpiredReadAfterTheExtensionLandedLeavesTheVisitorHoldingTheExtendedHold() throws Exception {
		payAnswerReadAfterAShift(36, (show) -> show.extendHold(show.view(show.visitorId()).holdId()),
				"the extension", (held, shifted) -> held.heldUntilMs() + SETTINGS.timers().holdMs());
	}

	/** The end the shift gives the hold in the database, from the hold and what the shift answered. */
	private interface ShiftedEnd {

		long of(HoldOutcome.Held held, Object shifted);

	}

	private void payAnswerReadAfterAShift(long seed, Function<LiveShow, Object> shift, String what,
			ShiftedEnd shiftedEnd) throws Exception {
		CountDownLatch answered = new CountDownLatch(1);
		CountDownLatch readTheAnswer = new CountDownLatch(1);
		SeatService seats = new SeatService(this.jdbc, this.transactions, this.openShows);
		PaymentService payments = new PaymentService(this.jdbc, this.transactions, seats, this.openShows,
				this.idempotency, this.bank, this.paymentSettings, this.clock, this.json) {

			@Override
			public PaymentAnswer pay(ShowSeats show, UUID buyerId, String idempotencyKey, PaymentRequest request,
					boolean staged) {
				PaymentAnswer answer = super.pay(show, buyerId, idempotencyKey, request, staged);
				answered.countDown();
				try {
					readTheAnswer.await(10, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				return answer;
			}

		};
		ShowService shows = new ShowService(seats, payments, this.store, this.check, this.openShows, SETTINGS,
				this.json, this.clock);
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
				CompletableFuture<PaymentAnswer> pay = CompletableFuture.supplyAsync(
						() -> show.pay(UUID.randomUUID().toString(), held.holdId(), SETTINGS.priceCoins()), threads);
				assertThat(answered.await(10, TimeUnit.SECONDS)).as("the pay request has its answer").isTrue();
				// The shift lands (database, then memory, then its busy mark ends) before the show reads the answer.
				letGo.countDown();
				rowLock.get(10, TimeUnit.SECONDS);
				Object result = shifted.get(10, TimeUnit.SECONDS);
				BuyerView beforeRead = show.view(show.visitorId());
				readTheAnswer.countDown();
				PaymentAnswer answer = pay.get(10, TimeUnit.SECONDS);
				BuyerView afterRead = show.view(show.visitorId());
				// The conductor looks again.
				stepTo(wall, show, show.clock().nowMs() + 200);
				BuyerView after = show.view(show.visitorId());
				long inTheDatabase = heldUntil(show, held.holdId());
				String seat = seatStatus(show, 1);
				System.out.println("review, a hold_expired read after " + what + " landed: held until "
						+ held.heldUntilMs() + "; " + what + ": " + result + "; before the answer was read, phase "
						+ beforeRead.phase() + ", held until in memory " + beforeRead.heldUntilMs() + "; the answer "
						+ answer.status() + " " + answer.body() + "; then phase " + afterRead.phase() + "; at "
						+ after.showTimeMs() + " ms: phase " + after.phase() + ", holdId " + after.holdId()
						+ ", held until in memory " + after.heldUntilMs() + "; seat 1 " + seat
						+ " in the database until " + inTheDatabase);

				assertThat(answer.status()).as("the pay request found the hold run out").isEqualTo(409);
				assertThat(this.json.readTree(answer.body()).get("code").stringValue()).isEqualTo("hold_expired");
				assertThat(beforeRead.heldUntilMs()).as(what + " in memory before the answer is read")
					.isEqualTo(shiftedEnd.of(held, result));
				assertThat(inTheDatabase).as(what + " in the database").isEqualTo(shiftedEnd.of(held, result));
				assertThat(seat).isEqualTo("HELD");
				assertThat(after.phase()).as("the visitor, whose hold the database keeps until " + inTheDatabase)
					.isEqualTo("held");
				assertThat(after.holdId()).isEqualTo(held.holdId());
				assertThat(after.heldUntilMs()).as("the hold's end in memory").isEqualTo(inTheDatabase);
			}
			finally {
				letGo.countDown();
				readTheAnswer.countDown();
			}
		}
		finally {
			end(show);
			shows.destroy();
		}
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
			System.out.println("review, pay answer after a shift: result " + show.result().get(60, TimeUnit.SECONDS).json());
		}
		catch (Exception ex) {
			System.out.println("review, pay answer after a shift: the show did not end cleanly: " + ex);
		}
	}

}
