package dev.seatrush.engine.payments;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.payments.IdempotencyStore.Claim;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Idempotency keys on the pay request (ARCHITECTURE.md Section 5, D12): the same key twice at once
 * gives one result and {@code 409 request_in_progress}; the same key with a different request
 * gives {@code 422}; a final answer is replayed; a {@code 202} leaves the key to its retry.
 */
class IdempotencyTests extends PaymentTestSupport {

	@Autowired
	private IdempotencyStore store;

	/**
	 * The second request comes while the first still waits for the bank (a staged late answer):
	 * {@code 409 request_in_progress}, and nothing else happens. The first ends with its own
	 * {@code 202}, and a retry then captures: one payment, one charge.
	 */
	@Test
	void theSameKeyTwiceAtOnceGivesOneResultAndRequestInProgress() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		CompletableFuture<PaymentAnswer> first = CompletableFuture.supplyAsync(() -> pay(scene, 0, key, held, true),
				Executors.newVirtualThreadPerTaskExecutor());
		UUID paymentId = awaitPaymentFor(held.holdId());
		PaymentAnswer second = pay(scene, 0, key, held, true);
		System.out.println("payments: the same key while the first request runs: " + second);
		assertThat(first).isNotDone();
		assertThat(second.status()).isEqualTo(409);
		assertThat(body(second)).containsEntry("code", "request_in_progress");
		assertThat(second.replayed()).isFalse();

		PaymentAnswer firstAnswer = first.get(15, TimeUnit.SECONDS);
		assertThat(firstAnswer.status()).isEqualTo(202);
		assertThat(paymentsOf(held.holdId())).singleElement().satisfies((payment) -> assertThat(payment.id()).isEqualTo(paymentId));
		PaymentAnswer retry = pay(scene, 0, key, held, true);
		assertThat(retry.status()).isEqualTo(201);
		assertThat(paymentsOf(held.holdId())).hasSize(1);
		assertThat(bankRowsOfShow(scene.id())).hasSize(1);
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	/** The same key with a different body: {@code 422 idempotency_key_reused}, and the key keeps its answer. */
	@Test
	void theSameKeyWithADifferentRequestIs422() {
		Scene scene = scene(new Hall(1, 3), 2);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		PaymentAnswer paid = pay(scene, 0, key, held, false);
		assertThat(paid.status()).isEqualTo(201);

		PaymentAnswer otherAmount = this.payments.pay(scene.seats(), scene.buyer(0), key,
				new PaymentRequest(held.holdId(), PRICE + 1), false);
		PaymentAnswer otherHold = this.payments.pay(scene.seats(), scene.buyer(0), key,
				new PaymentRequest(UUID.randomUUID(), PRICE), false);
		System.out.println("payments: the same key with another body: " + otherAmount);
		for (PaymentAnswer reused : new PaymentAnswer[] { otherAmount, otherHold }) {
			assertThat(reused.status()).isEqualTo(422);
			assertThat(body(reused)).containsEntry("code", "idempotency_key_reused");
		}
		// The key still answers its own request.
		PaymentAnswer replay = pay(scene, 0, key, held, false);
		assertThat(replay.replayed()).isTrue();
		assertThat(replay.body()).isEqualTo(paid.body());
		// Keys are per buyer: another buyer's request with the same key is a request of its own.
		HoldOutcome.Held other = hold(scene, 1, 3);
		assertThat(this.payments.pay(scene.seats(), scene.buyer(1), key, new PaymentRequest(other.holdId(), PRICE), false)
			.status()).isEqualTo(201);
	}

	/** An amount that is not the price is the engine's own {@code 422}: final, so it is replayed. */
	@Test
	void anAmountThatIsNotThePriceIs422AndReplayed() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		PaymentRequest wrong = new PaymentRequest(held.holdId(), 47);
		PaymentAnswer answer = this.payments.pay(scene.seats(), scene.buyer(0), key, wrong, false);
		assertThat(answer.status()).isEqualTo(422);
		assertThat(body(answer)).containsEntry("code", "amount_mismatch");
		assertThat(paymentsOf(held.holdId())).isEmpty();
		PaymentAnswer replay = this.payments.pay(scene.seats(), scene.buyer(0), key, wrong, false);
		assertThat(replay.replayed()).isTrue();
		assertThat(replay.body()).isEqualTo(answer.body());
	}

	/** A new key for a hold whose payment is live finds that payment: one payment per hold, whatever the keys. */
	@Test
	void aSecondKeyForTheSameHoldFindsItsPayment() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		PaymentAnswer first = pay(scene, 0, key(), held, true);
		assertThat(first.status()).isEqualTo(202);
		PaymentAnswer other = pay(scene, 0, key(), held, false);
		assertThat(other.status()).isEqualTo(201);
		assertThat(body(other)).containsEntry("paymentId", body(first).get("paymentId"))
			.containsEntry("settledBy", "retry")
			.containsEntry("retryFoundCharge", true);
		assertThat(paymentsOf(held.holdId())).hasSize(1);
		assertThat(bankRowsOfShow(scene.id())).hasSize(1);
	}

	/**
	 * A second key captures the payment while the first key's staged call still waits for the bank's
	 * late answer (from M3's review). Both requests answer for the same payment, and they give the same
	 * answer: {@code recoveredFromTimeout} is fixed when the payment is captured (Section 5), so the
	 * first call's timeout, which comes after the capture, changes nothing. Before, it set the flag, so
	 * the first key answered {@code true} and the second, already stored, {@code false}.
	 */
	@Test
	void aSecondKeyThatCapturesWhileTheFirstStillWaitsGetsTheSameAnswer() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String firstKey = key();
		String secondKey = key();
		CompletableFuture<PaymentAnswer> first = CompletableFuture.supplyAsync(() -> pay(scene, 0, firstKey, held, true),
				Executors.newVirtualThreadPerTaskExecutor());
		UUID paymentId = awaitPaymentFor(held.holdId());
		// The bank has the charge, and holds back its answer to the first call.
		awaitBankRow(paymentId);
		PaymentAnswer second = pay(scene, 0, secondKey, held, false);
		assertThat(first).as("the first call still waits for the bank").isNotDone();
		PaymentAnswer firstAnswer = first.get(15, TimeUnit.SECONDS);
		System.out.println("payments: a second key while the first waits: " + second + "; then the first key: " + firstAnswer);
		assertThat(second.status()).isEqualTo(201);
		assertThat(body(second)).containsEntry("paymentId", paymentId.toString())
			.containsEntry("settledBy", "retry")
			.containsEntry("recoveredFromTimeout", false)
			.containsEntry("retryFoundCharge", true);
		assertThat(firstAnswer.status()).isEqualTo(201);
		assertThat(firstAnswer.body()).as("the first key's answer, for the same payment").isEqualTo(second.body());
		assertThat(payment(paymentId).timedOut()).isFalse();
		// Each key replays its answer, and the two still agree.
		for (String key : new String[] { firstKey, secondKey }) {
			PaymentAnswer replay = pay(scene, 0, key, held, false);
			assertThat(replay.replayed()).isTrue();
			assertThat(replay.body()).isEqualTo(second.body());
		}
		assertThat(paymentsOf(held.holdId())).hasSize(1);
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	/** Paying for a hold that has run out: {@code 409 hold_expired}, no payment, no charge. */
	@Test
	void payingAfterTheHoldRanOutIsHoldExpiredWithoutACharge() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		scene.wall().advanceMs(held.heldUntilMs());
		PaymentAnswer answer = pay(scene, 0, key(), held, false);
		assertThat(answer.status()).isEqualTo(409);
		assertThat(body(answer)).containsEntry("code", "hold_expired").doesNotContainKey("refund");
		assertThat(paymentsOf(held.holdId())).isEmpty();
		assertThat(bankRowsOfShow(scene.id())).isEmpty();
	}

	/**
	 * The store's own rules: an in-progress claim blocks a second claim until it runs out; then the
	 * same request takes it over, and the first claim can no longer finish the row.
	 */
	@Test
	void aClaimThatRanOutIsTakenOverAndItsFirstHolderCannotFinishIt() {
		String scope = UUID.randomUUID().toString();
		String key = key();
		String hash = IdempotencyStore.hash("POST /x", "{}");
		Claim.Owned first = (Claim.Owned) this.store.claim(scope, key, "POST /x", hash);
		assertThat(first.resumed()).isFalse();
		assertThat(this.store.claim(scope, key, "POST /x", hash)).isInstanceOf(Claim.InProgress.class);
		assertThat(this.store.claim(scope, key, "POST /x", IdempotencyStore.hash("POST /x", "{\"a\":1}")))
			.isInstanceOf(Claim.Reused.class);
		this.clock.advance(Duration.ofSeconds(15));
		Claim.Owned second = (Claim.Owned) this.store.claim(scope, key, "POST /x", hash);
		assertThat(second.resumed()).isTrue();
		assertThat(this.store.done(first, 201, "{\"stale\":true}")).isFalse();
		assertThat(this.store.retryable(first)).isFalse();
		assertThat(this.store.done(second, 201, "{\"fresh\":true}")).isTrue();
		assertThat(this.store.claim(scope, key, "POST /x", hash)).isEqualTo(new Claim.Replay(201, "{\"fresh\":true}"));
	}

	/** A retryable key is taken over at once by the same request, with what the first one made. */
	@Test
	void aRetryableKeyIsResumedWithItsResource() {
		String scope = UUID.randomUUID().toString();
		String key = key();
		String hash = IdempotencyStore.hash("POST /x", "{}");
		Claim.Owned first = (Claim.Owned) this.store.claim(scope, key, "POST /x", hash);
		UUID made = UUID.randomUUID();
		assertThat(this.store.setResource(first, made)).isTrue();
		assertThat(this.store.retryable(first)).isTrue();
		Claim.Owned resumed = (Claim.Owned) this.store.claim(scope, key, "POST /x", hash);
		assertThat(resumed.resumed()).isTrue();
		assertThat(resumed.resourceId()).isEqualTo(made);
		assertThat(resumed.token()).isNotEqualTo(first.token());
	}

}
