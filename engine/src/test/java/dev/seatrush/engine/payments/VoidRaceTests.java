package dev.seatrush.engine.payments;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.TestShows;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Voids (ARCHITECTURE.md 6.4, D36): the reconciler voids the key of a payment the bank has no charge
 * for once it is 30 s old, and a void is a tombstone the bank never turns into a charge. A void
 * racing a late charge, in both orders: either the charge is settled, or there is no charge and
 * the payment is {@code CANCELLED}; never a charge with neither ticket nor refund. Since M3's second
 * review, a retry for a payment whose hold is gone voids its key at once if no earlier try charged it.
 */
class VoidRaceTests extends PaymentTestSupport {

	/**
	 * The void first: the charge is held back on its way to the bank; meanwhile the reconciler finds
	 * no charge for a 31 s old payment and voids its key. The charge then arrives and is refused, the
	 * payment is cancelled, and the same request makes a new payment for the hold (a new key) and
	 * charges it once.
	 */
	@Test
	void aVoidThatBeatsALateCharge() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch waiting = this.bank.holdNextChargeOf(scene.buyer(0), release);
		CompletableFuture<PaymentAnswer> paying = CompletableFuture.supplyAsync(() -> pay(scene, 0, key(), held, false),
				Executors.newVirtualThreadPerTaskExecutor());
		assertThat(waiting.await(10, TimeUnit.SECONDS)).isTrue();
		UUID first = awaitPaymentFor(held.holdId());
		this.clock.advance(Duration.ofSeconds(31));
		List<PaymentReconciler.Reconciled> run = reconciled(first);
		System.out.println("payments: void first: the reconciler: " + run);
		assertThat(run).singleElement().satisfies((step) -> assertThat(step.step()).isEqualTo("cancelled"));
		assertThat(payment(first).status()).isEqualTo(PaymentStatus.CANCELLED);
		assertThat(bankRow(first)).hasValueSatisfying((row) -> assertThat(row.status()).isEqualTo("VOIDED"));

		release.countDown();
		PaymentAnswer answer = paying.get(15, TimeUnit.SECONDS);
		System.out.println("payments: void first: the late charge's request answered: " + answer);
		assertThat(answer.status()).isEqualTo(201);
		Map<String, Object> captured = body(answer);
		UUID second = UUID.fromString((String) captured.get("paymentId"));
		assertThat(second).isNotEqualTo(first);
		assertThat(captured).containsEntry("settledBy", "answer").containsEntry("chargeCount", 1);
		// The late charge moved no money: its key is still the void.
		assertThat(bankRow(first)).hasValueSatisfying((row) -> assertThat(row.status()).isEqualTo("VOIDED"));
		assertThat(paymentsOf(held.holdId())).extracting(Payment::id, Payment::status)
			.containsExactly(org.assertj.core.groups.Tuple.tuple(first, PaymentStatus.CANCELLED),
					org.assertj.core.groups.Tuple.tuple(second, PaymentStatus.CAPTURED));
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	/**
	 * The charge first: the reconciler asks the bank and finds nothing, but before its void is sent
	 * the held charge reaches the bank. The void then answers with that charge, and the reconciler
	 * settles it rather than cancel it. The request that sent the charge settles it too, from the
	 * bank's answer; whichever of the two locks the payment first sells the seat, and both name the
	 * same ticket.
	 */
	@Test
	void aLateChargeThatBeatsTheVoid() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch waiting = this.bank.holdNextChargeOf(scene.buyer(0), release);
		CompletableFuture<PaymentAnswer> paying = CompletableFuture.supplyAsync(() -> pay(scene, 0, key(), held, false),
				Executors.newVirtualThreadPerTaskExecutor());
		assertThat(waiting.await(10, TimeUnit.SECONDS)).isTrue();
		UUID paymentId = awaitPaymentFor(held.holdId());
		this.bank.beforeNextVoid(() -> {
			release.countDown();
			awaitBankRow(paymentId);
		});
		this.clock.advance(Duration.ofSeconds(31));
		List<PaymentReconciler.Reconciled> run = reconciled(paymentId);
		System.out.println("payments: charge first: the reconciler: " + run);
		assertThat(run).singleElement().satisfies((step) -> {
			assertThat(step.step()).isEqualTo("settled");
			assertThat(step.settlement()).isInstanceOf(Settlement.Captured.class);
		});
		String reconcilerTicket = ((Settlement.Captured) run.getFirst().settlement()).ticket().id();

		PaymentAnswer answer = paying.get(15, TimeUnit.SECONDS);
		System.out.println("payments: charge first: the request answered: " + answer);
		assertThat(answer.status()).isEqualTo(201);
		Map<String, Object> captured = body(answer);
		assertThat(captured.get("settledBy")).isIn("answer", "reconciler");
		assertThat(ticketId(captured)).isEqualTo(reconcilerTicket);
		assertThat(bankRow(paymentId)).hasValueSatisfying((row) -> assertThat(row.status()).isEqualTo("CHARGED"));
		assertThat(paymentsOf(held.holdId())).singleElement()
			.satisfies((payment) -> assertThat(payment.status()).isEqualTo(PaymentStatus.CAPTURED));
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	/**
	 * A payment the bank never saw: the charge's connection dropped before it reached the bank. The
	 * reconciler leaves it alone while it is under 30 s old, then voids its key and cancels it. A
	 * retry with the same key then makes a new payment for the hold and charges once.
	 */
	@Test
	void aPaymentTheBankNeverSawIsVoidedThenCancelledAndARetryChargesOnce() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		this.bank.dropNextChargeOf(scene.buyer(0));
		PaymentAnswer first = pay(scene, 0, key, held, false);
		System.out.println("payments: a payment the bank never saw: " + first);
		assertThat(first.status()).isEqualTo(202);
		assertThat(body(first)).containsEntry("reason", "bank_error").containsEntry("staged", false);
		UUID neverSeen = UUID.fromString((String) body(first).get("paymentId"));
		assertThat(bankRow(neverSeen)).isEmpty();

		this.clock.advance(Duration.ofSeconds(20));
		assertThat(reconciled(neverSeen)).singleElement()
			.satisfies((step) -> assertThat(step.step()).as("under 30 s old").isEqualTo("waiting"));
		assertThat(payment(neverSeen).status()).isEqualTo(PaymentStatus.UNKNOWN);
		// The lease keeps it for 30 s.
		this.clock.advance(Duration.ofSeconds(30));
		List<PaymentReconciler.Reconciled> run = reconciled(neverSeen);
		System.out.println("payments: a payment the bank never saw, 50 s on: " + run);
		assertThat(run).singleElement().satisfies((step) -> assertThat(step.step()).isEqualTo("cancelled"));
		assertThat(payment(neverSeen).status()).isEqualTo(PaymentStatus.CANCELLED);
		assertThat(bankRow(neverSeen)).hasValueSatisfying((row) -> assertThat(row.status()).isEqualTo("VOIDED"));

		PaymentAnswer retry = pay(scene, 0, key, held, false);
		System.out.println("payments: the retry after CANCELLED: " + retry);
		assertThat(retry.status()).isEqualTo(201);
		Map<String, Object> captured = body(retry);
		UUID second = UUID.fromString((String) captured.get("paymentId"));
		assertThat(second).isNotEqualTo(neverSeen);
		assertThat(captured).containsEntry("settledBy", "answer").containsEntry("chargeCount", 1);
		assertThat(bankRowsOfShow(scene.id())).singleElement().satisfies((row) -> {
			assertThat(row.key()).isEqualTo(second);
			assertThat(row.status()).isEqualTo("CHARGED");
		});
		assertThat(TestShows.tickets(this.jdbc, scene.id())).singleElement()
			.satisfies((ticket) -> assertThat(ticket.paymentId()).isEqualTo(second));
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	/**
	 * A retry after the hold was lost, for a payment the bank never saw (from M3's second review): the
	 * hold ran out and was swept while the payment was unknown. The retry makes no charge for a seat it
	 * can no longer sell: it finds no charge for the key, voids the key and cancels the payment, and
	 * answers {@code 409 hold_expired} without a refund, as a first request after the hold ran out
	 * does. Before, it charged, found the hold gone and refunded: money moved only to go back.
	 */
	@Test
	void aRetryAfterTheHoldWasSweptChargesNothingWhenNoEarlierTryDid() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		UUID neverSeen = neverSeenPayment(scene, key, held);
		scene.wall().advanceMs(held.heldUntilMs());
		assertThat(this.seats.sweep(scene.seats())).containsExactly(2);

		PaymentAnswer retry = pay(scene, 0, key, held, false);
		System.out.println("payments: a retry after the hold was swept, the bank never saw the payment: " + retry);
		assertNothingCharged(scene, held, neverSeen, retry);
		PaymentAnswer replay = pay(scene, 0, key, held, false);
		assertThat(replay.replayed()).isTrue();
		assertThat(replay.body()).isEqualTo(retry.body());
	}

	/** The same through a second key, once another buyer took the seat after the hold ran out. */
	@Test
	void aSecondKeyAfterTheSeatWasTakenChargesNothingWhenNoEarlierTryDid() {
		Scene scene = scene(new Hall(1, 3), 2);
		HoldOutcome.Held held = hold(scene, 0, 2);
		UUID neverSeen = neverSeenPayment(scene, key(), held);
		scene.wall().advanceMs(held.heldUntilMs());
		hold(scene, 1, 2);

		PaymentAnswer other = pay(scene, 0, key(), held, false);
		System.out.println("payments: a second key after the seat was taken, the bank never saw the payment: " + other);
		assertNothingCharged(scene, held, neverSeen, other);
		assertThat(TestShows.seat(this.jdbc, scene.id(), 2).heldBy()).isEqualTo(scene.buyer(1));
	}

	/** A first call whose connection dropped before the bank: {@code 202 bank_error}, and no bank row. */
	private UUID neverSeenPayment(Scene scene, String key, HoldOutcome.Held held) {
		this.bank.dropNextChargeOf(scene.buyer(0));
		PaymentAnswer first = pay(scene, 0, key, held, false);
		assertThat(first.status()).isEqualTo(202);
		assertThat(body(first)).containsEntry("reason", "bank_error");
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
		assertThat(bankRow(paymentId)).isEmpty();
		return paymentId;
	}

	private void assertNothingCharged(Scene scene, HoldOutcome.Held held, UUID paymentId, PaymentAnswer answer) {
		assertThat(answer.status()).isEqualTo(409);
		assertThat(body(answer)).containsEntry("code", "hold_expired")
			.containsEntry("paymentId", paymentId.toString())
			.doesNotContainKey("refund");
		assertThat(paymentsOf(held.holdId())).singleElement()
			.satisfies((payment) -> assertThat(payment.status()).isEqualTo(PaymentStatus.CANCELLED));
		// The key is a tombstone at the bank, which moved no money; nothing was charged or refunded.
		assertThat(bankRow(paymentId)).hasValueSatisfying((row) -> assertThat(row.status()).isEqualTo("VOIDED"));
		assertThat(bankRowsOfShow(scene.id())).isEmpty();
		assertThat(count("SELECT count(*) FROM refunds WHERE payment_id = :id", Map.of("id", paymentId))).isZero();
		assertThat(TestShows.tickets(this.jdbc, scene.id())).isEmpty();
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(0, 0, 0, 0, 0, 0));
	}

	private List<PaymentReconciler.Reconciled> reconciled(UUID paymentId) {
		return this.reconciler.reconcileOnce().stream().filter((step) -> step.paymentId().equals(paymentId)).toList();
	}

}
