package dev.seatrush.engine.payments;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.seatrush.engine.bank.PretendBank;
import dev.seatrush.engine.bank.PretendBankOutbox;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.client.HttpClientErrorException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * Pretend Bank (ARCHITECTURE.md 6.4), over HTTP through the engine's own client: one key is at
 * most one charge; a void is a tombstone that refuses a later charge and never changes one; one
 * refund per charge; the payer query; and its callbacks, two copies of each event, sometimes a
 * refund's before its charge's.
 */
class PretendBankTests extends PaymentTestSupport {

	@Autowired
	@Qualifier("bankClient")
	private BankClient client;

	@Autowired
	private PretendBank pretendBank;

	@Test
	void oneKeyIsAtMostOneCharge() {
		UUID key = UUID.randomUUID();
		UUID show = UUID.randomUUID();
		UUID payer = UUID.randomUUID();
		BankCharge first = this.client.charge(key, show, payer, PRICE, false);
		BankCharge again = this.client.charge(key, show, payer, PRICE, false);
		assertThat(first.replayed()).isFalse();
		assertThat(first.isCharged()).isTrue();
		assertThat(again.replayed()).isTrue();
		assertThat(again.chargeId()).isEqualTo(first.chargeId());
		assertThat(count("SELECT count(*) FROM bank.charges WHERE key = :key", Map.of("key", key))).isEqualTo(1);
		// The same key for another charge is refused.
		assertThatExceptionOfType(HttpClientErrorException.class)
			.isThrownBy(() -> this.client.charge(key, show, payer, PRICE - 1, false))
			.satisfies((ex) -> assertThat(ex.getStatusCode().value()).isEqualTo(422));
	}

	@Test
	void aVoidIsATombstoneThatRefusesALaterCharge() {
		UUID key = UUID.randomUUID();
		BankCharge voided = this.client.voidCharge(key);
		assertThat(voided.isVoid()).isTrue();
		assertThat(voided.replayed()).isFalse();
		BankCharge refused = this.client.charge(key, UUID.randomUUID(), UUID.randomUUID(), PRICE, false);
		assertThat(refused.isVoid()).isTrue();
		assertThat(refused.replayed()).isTrue();
		assertThat(refused.amountCoins()).isNull();
		assertThat(bankRow(key)).hasValueSatisfying((row) -> assertThat(row.status()).isEqualTo("VOIDED"));
	}

	@Test
	void aVoidAfterAChargeAnswersWithTheChargeAndChangesNothing() {
		UUID key = UUID.randomUUID();
		BankCharge charge = this.client.charge(key, UUID.randomUUID(), UUID.randomUUID(), PRICE, false);
		BankCharge voided = this.client.voidCharge(key);
		assertThat(voided.isVoid()).isFalse();
		assertThat(voided.replayed()).isTrue();
		assertThat(voided.chargeId()).isEqualTo(charge.chargeId());
		assertThat(bankRow(key)).hasValueSatisfying((row) -> assertThat(row.status()).isEqualTo("CHARGED"));
	}

	@Test
	void aChargeIsRefundedOnceAndNothingElseIs() {
		UUID key = UUID.randomUUID();
		UUID show = UUID.randomUUID();
		UUID payer = UUID.randomUUID();
		this.client.charge(key, show, payer, PRICE, false);
		BankRefund refund = this.client.refund(key);
		BankRefund again = this.client.refund(key);
		assertThat(refund.replayed()).isFalse();
		assertThat(again.replayed()).isTrue();
		assertThat(again.refundId()).isEqualTo(refund.refundId());
		assertThat(count("SELECT count(*) FROM bank.refunds r JOIN bank.charges c ON c.id = r.charge_id WHERE c.key = :key",
				Map.of("key", key))).isEqualTo(1);
		assertThat(this.client.payerCharges(payer, show)).singleElement()
			.satisfies((charge) -> assertThat(charge.status()).isEqualTo("refunded"));
		// No charge, or a void: nothing to refund.
		assertThatExceptionOfType(HttpClientErrorException.class).isThrownBy(() -> this.client.refund(UUID.randomUUID()))
			.satisfies((ex) -> assertThat(ex.getStatusCode().value()).isEqualTo(404));
		UUID voidKey = UUID.randomUUID();
		this.client.voidCharge(voidKey);
		assertThatExceptionOfType(HttpClientErrorException.class).isThrownBy(() -> this.client.refund(voidKey))
			.satisfies((ex) -> assertThat(ex.getStatusCode().value()).isEqualTo(409));
	}

	@Test
	void thePayerQueryListsThePayersChargesInOneShow() {
		UUID payer = UUID.randomUUID();
		UUID show = UUID.randomUUID();
		UUID otherShow = UUID.randomUUID();
		UUID first = UUID.randomUUID();
		UUID second = UUID.randomUUID();
		this.client.charge(first, show, payer, PRICE, false);
		this.client.charge(second, show, payer, PRICE, false);
		this.client.charge(UUID.randomUUID(), otherShow, payer, PRICE, false);
		this.client.charge(UUID.randomUUID(), show, UUID.randomUUID(), PRICE, false);
		assertThat(this.client.payerCharges(payer, show)).extracting(BankCharge::key).containsExactlyInAnyOrder(first, second);
	}

	/**
	 * Every event is sent twice, both copies with its id, the second 1 to 3 s after the first; the
	 * first is due 2 s after the answer. A copy the engine answered with a 4xx counts as sent (this
	 * key is no payment of the engine's, so the callback route answers 404).
	 */
	@Test
	void everyEventIsSentTwiceTheSecondCopyOneToThreeSecondsLater() {
		UUID key = UUID.randomUUID();
		long chargedAt = this.clock.millis();
		this.client.charge(key, UUID.randomUUID(), UUID.randomUUID(), PRICE, false);
		Map<String, Object> event = outboxRow(key, "charge.succeeded");
		assertThat(event).containsEntry("due_at", chargedAt + 2_000).containsEntry("copies_sent", 0);
		this.clock.advance(Duration.ofMillis(1_999));
		assertThat(deliverDueFor(key)).isEmpty();
		this.clock.advance(Duration.ofMillis(1));
		List<PretendBankOutbox.Delivery> first = deliverDueFor(key);
		assertThat(first).singleElement().satisfies((delivery) -> {
			assertThat(delivery.copy()).isEqualTo(1);
			assertThat(delivery.status()).isEqualTo(404);
			assertThat(delivery.taken()).isTrue();
		});
		long gap = (Long) outboxRow(key, "charge.succeeded").get("due_at") - (chargedAt + 2_000);
		assertThat(gap).isBetween(1_000L, 3_000L);
		this.clock.advance(Duration.ofMillis(gap));
		List<PretendBankOutbox.Delivery> second = deliverDueFor(key);
		assertThat(second).singleElement().satisfies((delivery) -> {
			assertThat(delivery.copy()).isEqualTo(2);
			assertThat(delivery.event().eventId()).isEqualTo(first.getFirst().event().eventId());
		});
		this.clock.advance(Duration.ofSeconds(60));
		assertThat(deliverDueFor(key)).isEmpty();
		assertThat(outboxRow(key, "charge.succeeded")).containsEntry("copies_sent", 2);
		System.out.println("payments: an event's two copies, " + gap + " ms apart");
	}

	/** A charge answered late has its callback due 10 s after that answer: 16 s after the charge. */
	@Test
	void aLateAnswersCallbackIsDueSixteenSecondsAfterTheCharge() {
		UUID key = UUID.randomUUID();
		long chargedAt = this.clock.millis();
		// The bank's own step: the HTTP route waits the 6 s before it answers.
		this.pretendBank.charge(key, UUID.randomUUID(), "p", PRICE, true);
		assertThat(outboxRow(key, "charge.succeeded")).containsEntry("due_at", chargedAt + 16_000);
	}

	/**
	 * A refund's callback goes ahead of its charge's, while the charge's has not gone yet, for about
	 * half of all keys, fixed by the key: due 1 ms before it. For the other keys it is due 2 s after
	 * the refund, like any event.
	 */
	@Test
	void aRefundsEventIsSometimesDueBeforeItsChargesEvent() {
		int first = 0;
		int total = 400;
		for (int i = 0; i < total; i++) {
			if (PretendBank.refundEventFirst(UUID.randomUUID())) {
				first++;
			}
		}
		System.out.println("payments: refund event first for " + first + " of " + total + " random keys");
		assertThat(first).isBetween(total / 4, 3 * total / 4);
		for (boolean ahead : new boolean[] { true, false }) {
			UUID key = keyWhere(ahead);
			long now = this.clock.millis();
			this.pretendBank.charge(key, UUID.randomUUID(), "p", PRICE, true);
			this.clock.advance(Duration.ofSeconds(1));
			assertThat(this.pretendBank.refund(key).refund()).isNotNull();
			long chargeDue = (Long) outboxRow(key, "charge.succeeded").get("due_at");
			long refundDue = (Long) outboxRow(key, "charge.refunded").get("due_at");
			assertThat(chargeDue).isEqualTo(now + 16_000);
			// After a late answer the charge's callback waits 10 s, so the refund's, due 2 s after the
			// refund, comes first for every key.
			assertThat(refundDue).isEqualTo(now + 3_000).isLessThan(chargeDue);
		}
		// A refund whose callback would be due after the charge's: only a key that goes first moves ahead.
		UUID late = keyWhere(true);
		long now = this.clock.millis();
		this.pretendBank.charge(late, UUID.randomUUID(), "p", PRICE, false);
		this.clock.advance(Duration.ofMillis(1_500));
		this.pretendBank.refund(late);
		assertThat((Long) outboxRow(late, "charge.refunded").get("due_at"))
			.isEqualTo((Long) outboxRow(late, "charge.succeeded").get("due_at") - 1)
			.isEqualTo(now + 2_000 - 1);
		UUID inTurn = keyWhere(false);
		now = this.clock.millis();
		this.pretendBank.charge(inTurn, UUID.randomUUID(), "p", PRICE, false);
		this.clock.advance(Duration.ofMillis(1_500));
		this.pretendBank.refund(inTurn);
		assertThat((Long) outboxRow(inTurn, "charge.refunded").get("due_at")).isEqualTo(now + 1_500 + 2_000);
	}

	private static UUID keyWhere(boolean refundFirst) {
		while (true) {
			UUID key = UUID.randomUUID();
			if (PretendBank.refundEventFirst(key) == refundFirst) {
				return key;
			}
		}
	}

	private Map<String, Object> outboxRow(UUID key, String kind) {
		return this.jdbc.sql("""
				SELECT o.due_at, o.copies_sent FROM bank.outbox o JOIN bank.charges c ON c.id = o.charge_id
				 WHERE c.key = :key AND o.kind = :kind""")
			.param("key", key)
			.param("kind", kind)
			.query((rs, row) -> Map.<String, Object>of("due_at", rs.getLong("due_at"), "copies_sent",
					rs.getInt("copies_sent")))
			.single();
	}

}
