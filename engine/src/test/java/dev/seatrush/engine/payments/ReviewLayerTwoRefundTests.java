package dev.seatrush.engine.payments;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.seatrush.engine.bank.PretendBankOutbox;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.SeatState;
import dev.seatrush.engine.seats.TestShows;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * From the third review of M3. The refund path of 6.4, step 4, after layer 2 refuses the ticket
 * ({@code TicketRefusedException} in {@code settle()}, then {@code afterTicketRefused} in a new
 * transaction, {@code 409 payment_refunded}): no M3 test reached it through {@code PaymentService}.
 * The seat tests check that {@code sell()} throws with the right reason; nothing checked what the
 * payment does next.
 *
 * <p>It was reachable without a broken path: a buyer who has bought a seat holds no seat (a sold seat
 * is not {@code HELD}), so the buyer could hold another one and pay for it. The bank charges, then
 * {@code tickets_one_per_buyer} refuses the second ticket, and the charge must be refunded, once,
 * with the reason {@code buyer_has_ticket}.
 *
 * <p>Changed in M4's second review, whose must-fix was that path (a visitor whose payment a callback
 * or the reconciler had captured was given a second seat, charged and refunded): the seat service now
 * gives a buyer who has a ticket no hold, so the second hold is planted past it, as a failure of that
 * check would leave it, and the refund path is tested as before.
 */
class ReviewLayerTwoRefundTests extends PaymentTestSupport {

	@Test
	void aBuyerWhoAlreadyHasATicketAndPaysForASecondSeatIsRefundedOnTheAnswerPath() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held first = hold(scene, 0, 1);
		PaymentAnswer bought = pay(scene, 0, key(), first, false);
		assertThat(bought.status()).isEqualTo(201);

		HoldOutcome.Held second = plantHold(scene, 0, 2);
		String key = key();
		PaymentAnswer answer = pay(scene, 0, key, second, false);
		System.out.println("review: a buyer with a ticket pays for a second seat: " + answer);

		UUID paymentId = assertRefundedByLayerTwo(scene, answer);
		assertThat(payment(paymentId).settledBy()).isEqualTo(SettledBy.ANSWER);
		PaymentAnswer replay = pay(scene, 0, key, second, false);
		assertThat(replay.replayed()).isTrue();
		assertThat(replay.body()).isEqualTo(answer.body());
	}

	@Test
	void aBuyerWhoAlreadyHasATicketIsRefundedOnTheCallbackPathAndTheRetrySaysSo() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held first = hold(scene, 0, 1);
		assertThat(pay(scene, 0, key(), first, false).status()).isEqualTo(201);

		HoldOutcome.Held second = plantHold(scene, 0, 2);
		String key = key();
		PaymentAnswer staged = pay(scene, 0, key, second, true);
		assertThat(staged.status()).isEqualTo(202);
		UUID paymentId = UUID.fromString((String) body(staged).get("paymentId"));
		this.clock.advance(LATE_CHARGE_CALLBACK);
		List<PretendBankOutbox.Delivery> delivered = deliverDueFor(paymentId);
		System.out.println("review: the callback for a buyer with a ticket: " + delivered);
		assertThat(delivered).singleElement()
			.satisfies((delivery) -> assertThat(body(delivery.answer())).containsEntry("recorded", true)
				.containsEntry("payment", "refunded")
				.containsEntry("settledBy", "callback"));

		PaymentAnswer retry = pay(scene, 0, key, second, false);
		System.out.println("review: the retry after that callback: " + retry);
		assertRefundedByLayerTwo(scene, retry);
		assertThat(payment(paymentId).settledBy()).isEqualTo(SettledBy.CALLBACK);
	}

	/**
	 * A hold for a buyer who has a ticket, written straight into a free seat's row: since M4's second
	 * review the seat service refuses it ({@code already_holding}), so only a failure of that check
	 * would leave one.
	 */
	private HoldOutcome.Held plantHold(Scene scene, int buyer, int seatId) {
		UUID holdId = UUID.randomUUID();
		long heldUntilMs = scene.seats().clock().nowMs() + scene.seats().settings().holdMs();
		int planted = this.jdbc.sql("""
				UPDATE seats
				   SET status = 'HELD', hold_id = :holdId, held_by = :buyerId,
				       held_until_ms = :heldUntilMs, hold_extensions = 0
				 WHERE show_id = :showId AND seat_id = :seatId AND status = 'FREE'""")
			.param("holdId", holdId)
			.param("buyerId", scene.buyer(buyer))
			.param("heldUntilMs", heldUntilMs)
			.param("showId", scene.id())
			.param("seatId", seatId)
			.update();
		assertThat(planted).isEqualTo(1);
		return new HoldOutcome.Held(holdId, seatId, heldUntilMs, scene.seats().settings().maxExtensions(), false);
	}

	/** {@code 409 payment_refunded}, the payment refunded once for {@code buyer_has_ticket}, the money clean. */
	private UUID assertRefundedByLayerTwo(Scene scene, PaymentAnswer answer) {
		assertThat(answer.status()).isEqualTo(409);
		Map<String, Object> problem = body(answer);
		assertThat(problem).containsEntry("code", "payment_refunded").containsKey("paymentId");
		assertThat(refundStatus(problem)).isEqualTo("refunded");
		UUID paymentId = UUID.fromString((String) problem.get("paymentId"));
		Payment payment = payment(paymentId);
		assertThat(payment.status()).isEqualTo(PaymentStatus.REFUNDED);
		assertThat(payment.refundReason()).isEqualTo(RefundReason.BUYER_HAS_TICKET);
		assertThat(count("SELECT count(*) FROM refunds WHERE payment_id = :id AND reason = 'buyer_has_ticket'",
				Map.of("id", paymentId))).isEqualTo(1);
		assertThat(bankRow(paymentId)).hasValueSatisfying((row) -> assertThat(row.status()).isEqualTo("REFUNDED"));
		// One ticket, the first seat's; the second seat is still held by the buyer (the sale rolled back).
		assertThat(TestShows.tickets(this.jdbc, scene.id())).singleElement()
			.satisfies((ticket) -> assertThat(ticket.seatId()).isEqualTo(1));
		assertThat(TestShows.seat(this.jdbc, scene.id(), 2).status()).isEqualTo(SeatState.HELD);
		assertThat(scene.seats().secondTicketsRefused()).isZero();
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(2, 1, 1, 0, 0, 0));
		return paymentId;
	}

}
