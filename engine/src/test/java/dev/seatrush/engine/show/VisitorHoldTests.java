package dev.seatrush.engine.show;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.payments.PaymentReconciler;
import dev.seatrush.engine.seats.HoldOutcome;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the conductor does with the visitor once their hold's time is up (ARCHITECTURE.md 6.1, 6.3,
 * 6.4; added after M4's review, whose {@code ReviewCapturedBeforeHoldEndTests} covers a capture in the
 * second before). Until the hold's seat is swept or taken, a payment open for it can still buy the
 * seat, so the visitor goes back to choosing only once nothing can: a capture after the hold's time
 * is up but before the sweep gives the visitor their ticket; the sweep freeing the seat first sends
 * them back to choosing, and the payment is refunded; a hold without a payment sends them back at
 * once, as before.
 *
 * <p>On a wall clock moved by hand in steps of 50 ms, as real time would: two seats, no bots; the
 * doors at 500 ms, a hold of 3 s, so the visitor's hold ends at 3,500 ms; the show's sweeper sweeps
 * each whole second of show time, so the seat is swept at 4,000 ms. The visitor's first payment is
 * staged: the bank charges, and the engine's read times out ({@code 202}).
 */
@ShowTest
class VisitorHoldTests {

	static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 2L), Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("timers.holdMs", 3_000L),
			Map.entry("bots.count", 0L), Map.entry("bots.waitingAtDoors", 0L)));

	static final long HOLD_ENDS_AT_MS = 3_500;

	@Autowired
	private ShowService shows;

	@Autowired
	private PaymentReconciler reconciler;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aPaymentCapturedAfterTheHoldsTimeIsUpButBeforeTheSweepGivesTheVisitorTheirTicket() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = this.shows.create(11, SETTINGS, wall);
		try {
			UUID paymentId = holdAndPayStaged(show, wall);
			stepTo(wall, show, HOLD_ENDS_AT_MS + 100);
			BuyerView timeUp = show.view(show.visitorId());
			// The reconciler finds the bank's charge: the hold, run out but not swept, still buys the seat.
			String settled = reconcile(paymentId);
			stepTo(wall, show, HOLD_ENDS_AT_MS + 200);
			BuyerView after = await(show, (view) -> !view.phase().equals("paying"));
			System.out.println("visitor's hold: at " + timeUp.showTimeMs() + " ms, the hold's time up and its payment "
					+ "open: phase " + timeUp.phase() + "; the reconciler: " + settled + "; at " + after.showTimeMs()
					+ " ms: phase " + after.phase() + ", outcome " + after.outcome() + "; payment " + status(paymentId)
					+ ", the visitor's tickets " + tickets(show));
			assertThat(timeUp.phase()).as("the hold's time is up, but its payment can still buy the seat").isEqualTo("paying");
			assertThat(status(paymentId)).isEqualTo("CAPTURED");
			assertThat(tickets(show)).isEqualTo(1);
			assertThat(after.phase()).isEqualTo("done");
			assertThat(after.outcome()).isEqualTo("ticket");
		}
		finally {
			end(show, wall);
		}
	}

	@Test
	void theSweepFreeingTheSeatFirstSendsTheVisitorBackToChoosingAndThePaymentIsRefunded() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = this.shows.create(12, SETTINGS, wall);
		try {
			UUID paymentId = holdAndPayStaged(show, wall);
			stepTo(wall, show, HOLD_ENDS_AT_MS + 100);
			BuyerView timeUp = show.view(show.visitorId());
			// The sweep at 4,000 ms frees the seat: nothing can buy it with the hold any more.
			stepTo(wall, show, 4_300);
			BuyerView swept = await(show, (view) -> !view.phase().equals("paying"));
			String seat = seat(show);
			String settled = reconcile(paymentId);
			System.out.println("visitor's hold: at " + timeUp.showTimeMs() + " ms: phase " + timeUp.phase() + "; at "
					+ swept.showTimeMs() + " ms, after the sweep: phase " + swept.phase() + ", turn ends at "
					+ swept.turnEndsAtMs() + ", seat 1 " + seat + "; the reconciler: " + settled + "; payment "
					+ status(paymentId) + ", the visitor's tickets " + tickets(show));
			assertThat(timeUp.phase()).isEqualTo("paying");
			assertThat(seat).isEqualTo("FREE");
			assertThat(swept.phase()).isEqualTo("turn");
			assertThat(swept.holdId()).isNull();
			assertThat(swept.turnEndsAtMs()).isNotNull();
			assertThat(status(paymentId)).isEqualTo("REFUNDED");
			assertThat(tickets(show)).isZero();
			assertThat(show.view(show.visitorId()).phase()).isEqualTo("turn");
		}
		finally {
			end(show, wall);
		}
	}

	@Test
	void aHoldWithoutAPaymentSendsTheVisitorBackToChoosingAsSoonAsItsTimeIsUp() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = this.shows.create(13, SETTINGS, wall);
		try {
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			await(show, (view) -> view.phase().equals("turn"));
			HoldOutcome hold = show.hold(1, false);
			assertThat(hold).isInstanceOf(HoldOutcome.Held.class);
			stepTo(wall, show, HOLD_ENDS_AT_MS - 50);
			assertThat(show.view(show.visitorId()).phase()).isEqualTo("held");
			stepTo(wall, show, HOLD_ENDS_AT_MS + 50);
			BuyerView after = await(show, (view) -> !view.phase().equals("held"));
			String seat = seat(show);
			System.out.println("visitor's hold: no payment, at " + after.showTimeMs() + " ms: phase " + after.phase()
					+ ", turn ends at " + after.turnEndsAtMs() + ", seat 1 (not swept yet) " + seat);
			assertThat(after.phase()).isEqualTo("turn");
			assertThat(seat).isEqualTo("HELD");
		}
		finally {
			end(show, wall);
		}
	}

	/** The visitor's turn at the doors, a hold on seat 1 until 3,500 ms, and the staged payment's 202. */
	private static UUID holdAndPayStaged(LiveShow show, ManualWallClock wall) throws InterruptedException {
		wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
		await(show, (view) -> view.phase().equals("turn"));
		HoldOutcome hold = show.hold(1, false);
		assertThat(hold).isInstanceOf(HoldOutcome.Held.class);
		HoldOutcome.Held held = (HoldOutcome.Held) hold;
		assertThat(held.heldUntilMs()).isEqualTo(HOLD_ENDS_AT_MS);
		PaymentAnswer first = show.pay(UUID.randomUUID().toString(), held.holdId(), SETTINGS.priceCoins());
		assertThat(first.status()).isEqualTo(202);
		BuyerView paying = show.view(show.visitorId());
		assertThat(paying.phase()).isEqualTo("paying");
		return Objects.requireNonNull(paying.paymentId());
	}

	/** The reconciler's run, with the payment due now. */
	private String reconcile(UUID paymentId) {
		this.jdbc.sql("UPDATE payments SET next_check_at = 0 WHERE id = :id").param("id", paymentId).update();
		return this.reconciler.reconcileOnce()
			.stream()
			.filter((done) -> done.paymentId().equals(paymentId))
			.map(PaymentReconciler.Reconciled::step)
			.findFirst()
			.orElse("not leased");
	}

	private String status(UUID paymentId) {
		return this.jdbc.sql("SELECT status FROM payments WHERE id = :id").param("id", paymentId).query(String.class).single();
	}

	private long tickets(LiveShow show) {
		return this.jdbc.sql("SELECT count(*) FROM tickets WHERE show_id = :showId AND buyer_id = :buyerId")
			.param("showId", show.id())
			.param("buyerId", show.visitorId())
			.query(Long.class)
			.single();
	}

	/** Seat 1's status. */
	private String seat(LiveShow show) {
		return this.jdbc.sql("SELECT status FROM seats WHERE show_id = :showId AND seat_id = 1")
			.param("showId", show.id())
			.query(String.class)
			.single();
	}

	/** Moves show time on in steps of 50 ms, giving the show's threads a moment after each, as real time would. */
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

	/** Ends the show: the visitor's turn (if any) and the bots' 3:00 run out. */
	private static void end(LiveShow show, ManualWallClock wall) {
		wall.advanceMs(200_000);
		try {
			System.out.println("visitor's hold: result " + show.result().get(60, TimeUnit.SECONDS).json());
		}
		catch (Exception ex) {
			System.out.println("visitor's hold: the show did not end cleanly: " + ex);
		}
	}

}
