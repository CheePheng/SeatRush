package dev.seatrush.engine.payments;

import java.util.Map;
import java.util.UUID;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.SeatState;
import dev.seatrush.engine.seats.TestShows;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A pay request once its show is over, ending or ended ({@link PaymentService#payAfterEnd}; added after
 * M5's review, whose {@code ReviewReplayAfterEndTests} found that the key was not looked at once the
 * show had ended). The key decides first, as on a running show (D12): a stored answer is replayed, and
 * a key left retryable by a {@code 202} resumes its payment. But the show takes no new payment and makes
 * no new charge, as the reconciler would finish the payment (6.4): the charge an earlier try made is
 * settled, and a payment the bank never charged is voided, cancelled and answered
 * {@code 410 show_ended}, even while the show's end still keeps the hold for it.
 */
class PayAfterEndTests extends PaymentTestSupport {

	private static final String END_REASON = "visitor_left";

	@Test
	void aPaymentTheBankNeverSawIsVoidedNotChargedOnceTheShowIsOver() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		this.bank.dropNextChargeOf(scene.buyer(0));
		String key = key();
		PaymentAnswer first = pay(scene, 0, key, held, false);
		assertThat(first.status()).isEqualTo(202);
		assertThat(body(first)).containsEntry("reason", "bank_error");
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));

		PaymentAnswer tryAgain = payAfterEnd(scene, key, held);
		PaymentAnswer again = payAfterEnd(scene, key, held);
		System.out.println("pay after end: a payment the bank never saw, Try again: " + tryAgain + "; again: " + again);

		assertThat(tryAgain.status()).isEqualTo(410);
		assertThat(body(tryAgain)).containsEntry("code", "show_ended").containsEntry("endReason", END_REASON);
		assertThat(again.replayed()).isTrue();
		assertThat(again.body()).isEqualTo(tryAgain.body());
		assertThat(payment(paymentId).status()).isEqualTo(PaymentStatus.CANCELLED);
		assertThat(bankRow(paymentId)).hasValueSatisfying((row) -> assertThat(row.status()).isEqualTo("VOIDED"));
		assertThat(paymentsOf(held.holdId())).hasSize(1);
		// The hold is the show's end's to release; nothing sold it.
		assertThat(TestShows.seat(this.jdbc, scene.id(), 2).status()).isEqualTo(SeatState.HELD);
		assertThat(TestShows.tickets(this.jdbc, scene.id())).isEmpty();
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(0, 0, 0, 0, 0, 0));
	}

	@Test
	void tryAgainSettlesTheChargeTheFirstCallMadeOnceTheShowIsOver() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		this.bank.loseNextChargeAnswerOf(scene.buyer(0));
		String key = key();
		PaymentAnswer first = pay(scene, 0, key, held, false);
		assertThat(first.status()).isEqualTo(202);
		assertThat(body(first)).containsEntry("reason", "bank_timeout");
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));

		PaymentAnswer tryAgain = payAfterEnd(scene, key, held);
		PaymentAnswer again = payAfterEnd(scene, key, held);
		System.out.println("pay after end: Try again after a lost answer: " + tryAgain);

		assertThat(tryAgain.status()).isEqualTo(201);
		Map<String, Object> captured = body(tryAgain);
		assertThat(captured).containsEntry("paymentId", paymentId.toString())
			.containsEntry("settledBy", "retry")
			.containsEntry("retryFoundCharge", true)
			.containsEntry("recoveredFromTimeout", true)
			.containsEntry("chargeCount", 1);
		assertThat(again.replayed()).isTrue();
		assertThat(again.body()).isEqualTo(tryAgain.body());
		assertThat(TestShows.tickets(this.jdbc, scene.id())).singleElement()
			.satisfies((ticket) -> assertThat(ticket.seatId()).isEqualTo(2));
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	@Test
	void aNewKeyMakesNoPaymentOnceTheShowIsOver() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);

		PaymentAnswer answer = payAfterEnd(scene, key(), held);

		assertThat(answer.status()).isEqualTo(410);
		assertThat(body(answer)).containsEntry("code", "show_ended").containsEntry("endReason", END_REASON);
		assertThat(paymentsOf(held.holdId())).isEmpty();
		assertThat(bankRowsOfShow(scene.id())).isEmpty();
	}

	private PaymentAnswer payAfterEnd(Scene scene, String key, HoldOutcome.Held held) {
		return this.payments.payAfterEnd(scene.id(), scene.seats().hall(), scene.buyer(0), key,
				new PaymentRequest(held.holdId(), PRICE), END_REASON);
	}

}
