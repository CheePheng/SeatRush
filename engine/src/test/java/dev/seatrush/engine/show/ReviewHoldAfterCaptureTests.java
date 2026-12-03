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
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Second review of M4. ARCHITECTURE.md 6.1 (as built): "A hold asked for while holding reaches the
 * seat service, which answers already_holding", and "A seat sold with the hold, before or after its
 * time was up, makes the visitor done with a ticket". {@code LiveShow.hold} lets a visitor whose step
 * is {@code held} or {@code paying} through to the seat service, which answers
 * {@code already_holding} only through the one-hold-per-buyer index, that is, only while the old seat
 * is still {@code HELD}. Once a callback or the reconciler has captured the payment, the old seat is
 * {@code SOLD}: the index no longer covers it, and the seat service gives the visitor, who has a
 * ticket, a second hold. The conductor looks at a {@code paying} visitor's hold once a second of show
 * time (every look once the hold's time is up), and does not look while the visitor's own request
 * runs, so the window is up to a second of show time after each capture.
 *
 * <p>On a wall clock moved by hand: three seats, no bots; the doors at 500 ms; the visitor holds seat
 * 1 (2:00, as shipped) and pays: the staged timeout, {@code 202}. Show time moves on to 600 ms, so
 * the conductor has looked at the payment once (at 550 ms; its next look is due at 1,550 ms). The
 * reconciler then finds the bank's charge and captures the payment: seat 1 is sold, the ticket
 * written. At 600 ms the visitor asks for seat 2.
 */
@ShowTest
class ReviewHoldAfterCaptureTests {

	static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 3L), Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("bots.count", 0L),
			Map.entry("bots.waitingAtDoors", 0L)));

	@Autowired
	private ShowService shows;

	@Autowired
	private PaymentReconciler reconciler;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aVisitorWhosePaymentWasCapturedCannotHoldASecondSeat() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = this.shows.create(31, SETTINGS, wall);
		HoldOutcome second;
		String seatTwo;
		BuyerView afterSecondHold;
		@Nullable PaymentAnswer secondPayment = null;
		long ticketsAtTheEnd;
		long chargesAtTheBank;
		long refundsAtTheBank;
		try {
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			await(show, (view) -> view.phase().equals("turn"));
			HoldOutcome first = show.hold(1, false);
			assertThat(first).isInstanceOf(HoldOutcome.Held.class);
			HoldOutcome.Held held = (HoldOutcome.Held) first;
			PaymentAnswer staged = show.pay(UUID.randomUUID().toString(), held.holdId(), SETTINGS.priceCoins());
			assertThat(staged.status()).isEqualTo(202);
			UUID paymentId = Objects.requireNonNull(show.view(show.visitorId()).paymentId());

			stepTo(wall, show, 600);
			BuyerView paying = show.view(show.visitorId());
			assertThat(paying.phase()).isEqualTo("paying");
			assertThat(paying.heldUntilMs()).isEqualTo(120_500L);

			// The reconciler finds the bank's charge: the seat is sold with the hold, the ticket written.
			this.jdbc.sql("UPDATE payments SET next_check_at = 0 WHERE id = :id").param("id", paymentId).update();
			String step = this.reconciler.reconcileOnce()
				.stream()
				.filter((done) -> done.paymentId().equals(paymentId))
				.map(PaymentReconciler.Reconciled::step)
				.findFirst()
				.orElse("not leased");
			assertThat(step).isEqualTo("settled");
			assertThat(tickets(show)).isEqualTo(1);

			// Within the second before the conductor's next look at the payment, the visitor asks for seat 2.
			second = show.hold(2, false);
			seatTwo = seat(show, 2);
			afterSecondHold = show.view(show.visitorId());
			if (second instanceof HoldOutcome.Held got) {
				// What a payment for it does: the bank charges, the ticket is refused, the charge refunded.
				secondPayment = show.pay(UUID.randomUUID().toString(), got.holdId(), SETTINGS.priceCoins());
			}
			BuyerView afterSecondPayment = show.view(show.visitorId());
			ticketsAtTheEnd = tickets(show);
			chargesAtTheBank = this.jdbc
				.sql("SELECT count(*) FROM bank.charges WHERE show_id = :showId AND payer_ref = :payer AND status <> 'VOIDED'")
				.param("showId", show.id())
				.param("payer", show.visitorId().toString())
				.query(Long.class)
				.single();
			refundsAtTheBank = this.jdbc.sql("""
					SELECT count(*) FROM bank.refunds r JOIN bank.charges c ON c.id = r.charge_id
					 WHERE c.show_id = :showId AND c.payer_ref = :payer""")
				.param("showId", show.id())
				.param("payer", show.visitorId().toString())
				.query(Long.class)
				.single();
			System.out.println("review 2 of M4, hold after a capture: the reconciler " + step + " the visitor's payment at "
					+ paying.showTimeMs() + " ms (the visitor's tickets: 1); the visitor's hold on seat 2 at "
					+ afterSecondHold.showTimeMs() + " ms: " + second + "; seat 2 " + seatTwo + "; the visitor's view: phase "
					+ afterSecondHold.phase() + ", hold " + afterSecondHold.holdId() + " on seat " + afterSecondHold.seatId()
					+ ", outcome " + afterSecondHold.outcome() + "; a payment for that hold: " + secondPayment
					+ "; then phase " + afterSecondPayment.phase() + ", outcome " + afterSecondPayment.outcome()
					+ "; the visitor's tickets " + ticketsAtTheEnd + ", charges at the bank " + chargesAtTheBank
					+ ", refunds " + refundsAtTheBank);
		}
		finally {
			end(show, wall);
		}
		// The visitor has a ticket: the seat service must not give them a second seat.
		assertThat(second).as("a hold for a visitor whose payment was captured").isNotInstanceOf(HoldOutcome.Held.class);
		assertThat(seatTwo).as("seat 2").isEqualTo("FREE");
		assertThat(chargesAtTheBank).as("the visitor's charges at the bank").isEqualTo(1);
	}

	private long tickets(LiveShow show) {
		return this.jdbc.sql("SELECT count(*) FROM tickets WHERE show_id = :showId AND buyer_id = :buyerId")
			.param("showId", show.id())
			.param("buyerId", show.visitorId())
			.query(Long.class)
			.single();
	}

	private String seat(LiveShow show, int seatId) {
		return this.jdbc.sql("SELECT status FROM seats WHERE show_id = :showId AND seat_id = :seatId")
			.param("showId", show.id())
			.param("seatId", seatId)
			.query(String.class)
			.single();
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

	/** Ends the show: the holds, the turns and the bots' 3:00 run out, in steps of 200 s. */
	private static void end(LiveShow show, ManualWallClock wall) {
		try {
			for (int round = 0; round < 5 && !show.result().isDone(); round++) {
				wall.advanceMs(200_000);
				Thread.sleep(500);
			}
			System.out.println("review 2 of M4, hold after a capture: result " + show.result().get(60, TimeUnit.SECONDS).json());
		}
		catch (Exception ex) {
			System.out.println("review 2 of M4, hold after a capture: the show did not end cleanly: " + ex);
		}
	}

}
