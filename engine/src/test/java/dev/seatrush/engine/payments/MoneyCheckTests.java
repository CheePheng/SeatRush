package dev.seatrush.engine.payments;

import java.util.UUID;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A checker that cannot fail proves nothing (ARCHITECTURE.md 6.5, 6.6): each money count is made
 * non-zero by a ledger row planted past the payment code. The two ledgers meet only where the bank's
 * key equals the engine's payment id.
 */
class MoneyCheckTests extends PaymentTestSupport {

	@Test
	void aShowPaidThroughTheEngineIsClean() {
		Paid paid = paidShow();
		assertThat(this.moneyCheck.check(paid.scene().id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	/** A second charge for a buyer with one ticket: charged twice, and a charge with no ticket or refund. */
	@Test
	void aSecondChargeForTheSameBuyerIsChargedTwice() {
		Paid paid = paidShow();
		plantCharge(paid.scene().id(), paid.scene().buyer(0), PRICE);
		MoneyCheckResult result = this.moneyCheck.check(paid.scene().id());
		System.out.println("checker-must-fail, money, a second charge: " + result);
		assertThat(result).isEqualTo(new MoneyCheckResult(2, 1, 0, 1, 1, 0));
	}

	/** A charge with neither a ticket nor a refund, for a buyer with no ticket. */
	@Test
	void aChargeWithNeitherTicketNorRefundIsCounted() {
		Paid paid = paidShow();
		plantCharge(paid.scene().id(), paid.scene().buyer(1), PRICE);
		MoneyCheckResult result = this.moneyCheck.check(paid.scene().id());
		System.out.println("checker-must-fail, money, a charge without ticket or refund: " + result);
		assertThat(result.chargesWithoutTicketOrRefund()).isEqualTo(1);
		assertThat(result.chargedTwice()).isEqualTo(1);
		assertThat(result.clean()).isFalse();
	}

	/** A ticket whose charge the bank refunded: a ticket without one net charge. */
	@Test
	void aTicketWhoseChargeWasRefundedHasNoCharge() {
		Paid paid = paidShow();
		this.jdbc.sql("""
				INSERT INTO bank.refunds (id, charge_id, created_at_wall_ms)
				SELECT :id, c.id, 0 FROM bank.charges c WHERE c.key = :key""")
			.param("id", UUID.randomUUID())
			.param("key", paid.paymentId())
			.update();
		MoneyCheckResult result = this.moneyCheck.check(paid.scene().id());
		System.out.println("checker-must-fail, money, a refunded ticket: " + result);
		assertThat(result).isEqualTo(new MoneyCheckResult(1, 1, 1, 0, 0, 1));
	}

	/** A ticket whose charge is not the price. */
	@Test
	void aTicketChargedTheWrongAmountHasNoChargeAtThePrice() {
		Paid paid = paidShow();
		this.jdbc.sql("UPDATE bank.charges SET amount_coins = :amount WHERE key = :key")
			.param("amount", PRICE - 1)
			.param("key", paid.paymentId())
			.update();
		MoneyCheckResult result = this.moneyCheck.check(paid.scene().id());
		System.out.println("checker-must-fail, money, the wrong amount: " + result);
		assertThat(result.ticketsWithoutOneCharge()).isEqualTo(1);
		assertThat(result.clean()).isFalse();
	}

	private record Paid(Scene scene, UUID paymentId) {
	}

	/** Buyer 0 paid for seat 2, through the engine; buyer 1 has nothing. */
	private Paid paidShow() {
		Scene scene = scene(new Hall(1, 3), 2);
		HoldOutcome.Held held = hold(scene, 0, 2);
		PaymentAnswer answer = pay(scene, 0, key(), held, false);
		assertThat(answer.status()).isEqualTo(201);
		return new Paid(scene, UUID.fromString((String) body(answer).get("paymentId")));
	}

	private void plantCharge(UUID showId, UUID payer, int amount) {
		this.jdbc.sql("""
				INSERT INTO bank.charges (id, key, show_id, payer_ref, amount_coins, status, created_at_wall_ms)
				VALUES (:id, :key, :showId, :payer, :amount, 'CHARGED', 0)""")
			.param("id", UUID.randomUUID())
			.param("key", UUID.randomUUID())
			.param("showId", showId)
			.param("payer", payer.toString())
			.param("amount", amount)
			.update();
	}

}
