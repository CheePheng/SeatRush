package dev.seatrush.engine.payments;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.bank.PretendBankOutbox;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.SeatCheckResult;
import dev.seatrush.engine.seats.TestShows;
import dev.seatrush.engine.seats.TestShows.TicketRow;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The payment flow of ARCHITECTURE.md 6.4 with the shipped timings: the engine's read times out at
 * 4 s, and the staged charge's answer comes after 6 s. Each order of the four settle paths ends with
 * one charge and one ticket, and the slower path returns the same ticket.
 */
class PaymentOrderTests extends PaymentTestSupport {

	@Test
	void anAnswerInTimeCapturesWithOneCharge() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		PaymentAnswer answer = pay(scene, 0, key(), held, false);
		Map<String, Object> body = body(answer);
		System.out.println("payments: an answer in time: " + answer);
		assertThat(answer.status()).isEqualTo(201);
		assertThat(body).containsEntry("status", "captured")
			.containsEntry("settledBy", "answer")
			.containsEntry("recoveredFromTimeout", false)
			.containsEntry("retryFoundCharge", null)
			.containsEntry("chargeCount", 1);
		assertThat(body.get("ticket")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
			.containsEntry("seatId", 2)
			.containsEntry("row", "A")
			.containsEntry("number", 2)
			.containsEntry("block", "Front centre");
		assertOneChargeOneTicket(scene, held, ticketId(body));
	}

	/**
	 * The staged timeout (Done when, first item): the bank commits the charge and answers after 6 s,
	 * the engine's read times out at 4 s, and the retry with the same key finds that charge: one
	 * charge, recovered from the timeout, settled by the retry. The retry, sent the moment the
	 * {@code 202} arrives, does not meet {@code 409 request_in_progress}.
	 */
	@Test
	void aLateAnswerThenARetryWithTheSameKeyChargesOnce() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		long started = System.nanoTime();
		PaymentAnswer first = pay(scene, 0, key, held, true);
		long firstMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
		PaymentAnswer retry = pay(scene, 0, key, held, true);
		long bothMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
		System.out.println("payments: staged timeout: first answer after " + firstMs + " ms: " + first);
		System.out.println("payments: staged timeout: the retry answered " + (bothMs - firstMs) + " ms later: " + retry);

		assertThat(first.status()).isEqualTo(202);
		Map<String, Object> unknown = body(first);
		assertThat(unknown).containsEntry("status", "unknown")
			.containsEntry("reason", "bank_timeout")
			.containsEntry("staged", true);
		assertThat(((Number) unknown.get("heldUntilMs")).longValue()).isEqualTo(held.heldUntilMs());
		// A real socket timeout at 4 s, well before the bank's late answer at 6 s.
		assertThat(firstMs).isBetween(4_000L, 5_900L);

		assertThat(retry.status()).as("the retry never meets 409 request_in_progress").isEqualTo(201);
		Map<String, Object> captured = body(retry);
		assertThat(captured).containsEntry("settledBy", "retry")
			.containsEntry("recoveredFromTimeout", true)
			.containsEntry("retryFoundCharge", true)
			.containsEntry("chargeCount", 1);
		assertThat(retry.replayed()).isFalse();
		// The retry came back before the bank's late answer would have.
		assertThat(bothMs).isLessThan(6_000L);
		assertOneChargeOneTicket(scene, held, ticketId(captured));

		// The final answer is stored with the key, and replayed.
		PaymentAnswer replay = pay(scene, 0, key, held, true);
		assertThat(replay.replayed()).isTrue();
		assertThat(replay.status()).isEqualTo(201);
		assertThat(replay.body()).isEqualTo(retry.body());
	}

	/**
	 * A retry after a first call that never reached the bank (its connection dropped): no earlier try
	 * charged the key, so the retry's own call makes the charge, and the answer says so with
	 * {@code retryFoundCharge: false} (from M3's second review: the {@code 201} did not say whether a
	 * retry found an earlier try's charge or made one, and Appendix A's line for a retry says it found
	 * one). It is stored with the payment, so a second key for the hold gets the same answer.
	 */
	@Test
	void aRetryAfterAFirstCallThatNeverReachedTheBankMakesTheChargeAndSaysSo() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		this.bank.dropNextChargeOf(scene.buyer(0));
		PaymentAnswer first = pay(scene, 0, key, held, false);
		assertThat(first.status()).isEqualTo(202);
		assertThat(body(first)).containsEntry("reason", "bank_error");
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
		assertThat(bankRow(paymentId)).isEmpty();

		PaymentAnswer retry = pay(scene, 0, key, held, false);
		System.out.println("payments: a retry after a first call that never reached the bank: " + retry);
		assertThat(retry.status()).isEqualTo(201);
		Map<String, Object> captured = body(retry);
		assertThat(captured).containsEntry("paymentId", paymentId.toString())
			.containsEntry("settledBy", "retry")
			.containsEntry("recoveredFromTimeout", true)
			.containsEntry("retryFoundCharge", false)
			.containsEntry("chargeCount", 1);
		assertOneChargeOneTicket(scene, held, ticketId(captured));
		PaymentAnswer otherKey = pay(scene, 0, key(), held, false);
		assertThat(otherKey.body()).as("a second key's answer for the same payment").isEqualTo(retry.body());
	}

	/**
	 * The callback arrives while the engine still waits for the bank: it settles first. The request's
	 * read then times out, after the capture, which changes nothing: the request answers with the
	 * callback's ticket and {@code recoveredFromTimeout: false}, since no call had timed out when the
	 * payment was captured (Section 5). Changed after M3's review: the late timeout set the flag, so
	 * an answer given before it (another key's, or a status read) and one given after it disagreed.
	 */
	@Test
	void theCallbackBeforeTheTimeout() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		CompletableFuture<PaymentAnswer> paying = CompletableFuture.supplyAsync(() -> pay(scene, 0, key(), held, true),
				Executors.newVirtualThreadPerTaskExecutor());
		UUID paymentId = awaitPaymentFor(held.holdId());
		awaitBankRow(paymentId);
		this.clock.advance(LATE_CHARGE_CALLBACK);
		List<PretendBankOutbox.Delivery> delivered = deliverDueFor(paymentId);
		assertThat(paying).as("the engine still waits for the bank's answer").isNotDone();
		assertThat(delivered).hasSize(1);
		Map<String, Object> callback = body(delivered.getFirst().answer());
		System.out.println("payments: callback before the timeout: " + callback);
		assertThat(callback).containsEntry("recorded", true)
			.containsEntry("payment", "captured")
			.containsEntry("settledBy", "callback");
		assertThat(payment(paymentId).status()).isEqualTo(PaymentStatus.CAPTURED);

		PaymentAnswer answer = paying.get(10, TimeUnit.SECONDS);
		System.out.println("payments: the request that timed out then answered: " + answer);
		assertThat(answer.status()).isEqualTo(201);
		Map<String, Object> captured = body(answer);
		assertThat(captured).containsEntry("settledBy", "callback")
			.containsEntry("recoveredFromTimeout", false)
			.containsEntry("retryFoundCharge", null);
		assertThat(payment(paymentId).timedOut()).isFalse();
		assertThat(ticketId(captured)).isEqualTo(callback.get("ticketId"));
		assertOneChargeOneTicket(scene, held, ticketId(captured));
	}

	@Test
	void theCallbackBetweenTheTimeoutAndTheRetry() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		PaymentAnswer first = pay(scene, 0, key, held, true);
		assertThat(first.status()).isEqualTo(202);
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
		this.clock.advance(LATE_CHARGE_CALLBACK);
		List<PretendBankOutbox.Delivery> delivered = deliverDueFor(paymentId);
		assertThat(delivered).hasSize(1);
		Map<String, Object> callback = body(delivered.getFirst().answer());
		assertThat(callback).containsEntry("settledBy", "callback");

		PaymentAnswer retry = pay(scene, 0, key, held, true);
		System.out.println("payments: callback between the timeout and the retry; the retry: " + retry);
		assertThat(retry.status()).isEqualTo(201);
		Map<String, Object> captured = body(retry);
		assertThat(captured).containsEntry("settledBy", "callback").containsEntry("recoveredFromTimeout", true);
		assertThat(ticketId(captured)).isEqualTo(callback.get("ticketId"));
		assertOneChargeOneTicket(scene, held, ticketId(captured));
	}

	/** The callback after the retry, both copies of it: the payment is already settled; nothing changes. */
	@Test
	void theCallbackAfterTheRetry() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		assertThat(pay(scene, 0, key, held, true).status()).isEqualTo(202);
		PaymentAnswer retry = pay(scene, 0, key, held, true);
		assertThat(retry.status()).isEqualTo(201);
		Map<String, Object> captured = body(retry);
		assertThat(captured).containsEntry("settledBy", "retry");
		UUID paymentId = UUID.fromString((String) captured.get("paymentId"));

		this.clock.advance(LATE_CHARGE_CALLBACK);
		List<PretendBankOutbox.Delivery> firstCopy = deliverDueFor(paymentId);
		this.clock.advance(Duration.ofSeconds(3));
		List<PretendBankOutbox.Delivery> secondCopy = deliverDueFor(paymentId);
		System.out.println("payments: callback after the retry: " + firstCopy + " then " + secondCopy);
		assertThat(firstCopy).singleElement().satisfies((delivery) -> {
			assertThat(delivery.copy()).isEqualTo(1);
			Map<String, Object> answer = body(delivery.answer());
			assertThat(answer).containsEntry("recorded", true).containsEntry("settledBy", "retry");
			// The slower path returns the same ticket.
			assertThat(answer.get("ticketId")).isEqualTo(ticketId(captured));
		});
		assertThat(secondCopy).singleElement().satisfies((delivery) -> {
			assertThat(delivery.copy()).isEqualTo(2);
			assertThat(delivery.event().eventId()).isEqualTo(firstCopy.getFirst().event().eventId());
			assertThat(body(delivery.answer())).containsEntry("recorded", false);
		});
		assertThat(count("SELECT count(*) FROM payment_events WHERE payment_id = :id", Map.of("id", paymentId)))
			.isEqualTo(1);
		assertOneChargeOneTicket(scene, held, ticketId(captured));
	}

	@Test
	void theReconcilerBeforeTheRetry() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		PaymentAnswer first = pay(scene, 0, key, held, true);
		assertThat(first.status()).isEqualTo(202);
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
		// An UNKNOWN payment is checked again 20 s later.
		this.clock.advance(Duration.ofSeconds(19));
		assertThat(reconciled(paymentId)).isEmpty();
		this.clock.advance(Duration.ofSeconds(1));
		List<PaymentReconciler.Reconciled> run = reconciled(paymentId);
		System.out.println("payments: the reconciler before the retry: " + run);
		assertThat(run).singleElement().satisfies((step) -> {
			assertThat(step.step()).isEqualTo("settled");
			assertThat(step.settlement()).isInstanceOf(Settlement.Captured.class);
		});
		String reconcilerTicket = ((Settlement.Captured) run.getFirst().settlement()).ticket().id();

		PaymentAnswer retry = pay(scene, 0, key, held, true);
		assertThat(retry.status()).isEqualTo(201);
		Map<String, Object> captured = body(retry);
		assertThat(captured).containsEntry("settledBy", "reconciler")
			.containsEntry("recoveredFromTimeout", true)
			.containsEntry("retryFoundCharge", null);
		assertThat(ticketId(captured)).isEqualTo(reconcilerTicket);
		assertOneChargeOneTicket(scene, held, reconcilerTicket);
	}

	/**
	 * The retry and the reconciler at the same moment, three payments made unknown by the staged
	 * timeout, so that both paths are under way for each, holding the bank's answer. One reconciler
	 * run leases all three. Payment 1: the reconciler has the charge, and the retry, started then,
	 * settles first. Payment 2: the retry has sent its charge, held on the way to the bank, and the
	 * reconciler settles first. Payment 3: the reconciler has the charge and the retry is let go at
	 * the same instant, so whichever locks the payment first settles it. Each time the other path
	 * returns the same ticket, and each payment has one charge and one ticket.
	 */
	@Test
	void theRetryAndTheReconcilerAtTheSameMoment() throws Exception {
		List<Scene> scenes = new ArrayList<>();
		List<HoldOutcome.Held> holds = new ArrayList<>();
		List<String> keys = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			Scene scene = scene(new Hall(1, 3), 1);
			scenes.add(scene);
			holds.add(hold(scene, 0, 2));
			keys.add(key());
		}
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		List<CompletableFuture<PaymentAnswer>> firsts = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			int n = i;
			firsts.add(CompletableFuture.supplyAsync(() -> pay(scenes.get(n), 0, keys.get(n), holds.get(n), true),
					executor));
		}
		List<UUID> paymentIds = new ArrayList<>();
		for (CompletableFuture<PaymentAnswer> first : firsts) {
			PaymentAnswer answer = first.get(15, TimeUnit.SECONDS);
			assertThat(answer.status()).isEqualTo(202);
			paymentIds.add(UUID.fromString((String) body(answer).get("paymentId")));
		}
		this.clock.advance(Duration.ofSeconds(20));

		// Payment 1: the retry runs while the reconciler holds the charge it found.
		CompletableFuture<PaymentAnswer> retryFirst = new CompletableFuture<>();
		this.bank.afterNextFindChargeOf(paymentIds.get(0), () -> retryFirst
			.complete(CompletableFuture.supplyAsync(() -> pay(scenes.get(0), 0, keys.get(0), holds.get(0), true), executor)
				.join()));
		// Payment 2: the retry's charge waits on its way to the bank while the reconciler runs.
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch held = this.bank.holdNextChargeOf(scenes.get(1).buyer(0), release);
		CompletableFuture<PaymentAnswer> retrySecond = CompletableFuture
			.supplyAsync(() -> pay(scenes.get(1), 0, keys.get(1), holds.get(1), true), executor);
		assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
		// Payment 3: both let go together.
		CyclicBarrier together = new CyclicBarrier(2);
		CompletableFuture<PaymentAnswer> retryTogether = CompletableFuture.supplyAsync(() -> {
			await(together);
			return pay(scenes.get(2), 0, keys.get(2), holds.get(2), true);
		}, executor);
		this.bank.afterNextFindChargeOf(paymentIds.get(2), () -> await(together));

		Map<UUID, PaymentReconciler.Reconciled> byReconciler = new HashMap<>();
		this.reconciler.reconcileOnce().forEach((step) -> byReconciler.put(step.paymentId(), step));
		release.countDown();
		List<PaymentAnswer> retries = List.of(retryFirst.get(15, TimeUnit.SECONDS),
				retrySecond.get(15, TimeUnit.SECONDS), retryTogether.get(15, TimeUnit.SECONDS));

		List<String> settledBy = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			PaymentAnswer retry = retries.get(i);
			assertThat(retry.status()).isEqualTo(201);
			Map<String, Object> captured = body(retry);
			settledBy.add((String) captured.get("settledBy"));
			PaymentReconciler.Reconciled step = byReconciler.get(paymentIds.get(i));
			assertThat(step).as("payment %d: the reconciler leased it", i + 1).isNotNull();
			assertThat(step.settlement()).isInstanceOf(Settlement.Captured.class);
			// Both paths name the same ticket.
			assertThat(((Settlement.Captured) step.settlement()).ticket().id()).isEqualTo(ticketId(captured));
			assertOneChargeOneTicket(scenes.get(i), holds.get(i), ticketId(captured));
		}
		System.out.println("payments: retry and reconciler at the same moment: settled by " + settledBy
				+ " (the retry first, the reconciler first, both let go together)");
		assertThat(settledBy.get(0)).isEqualTo("retry");
		assertThat(settledBy.get(1)).isEqualTo("reconciler");
		assertThat(settledBy.get(2)).isIn("retry", "reconciler");
	}

	private List<PaymentReconciler.Reconciled> reconciled(UUID paymentId) {
		return this.reconciler.reconcileOnce().stream().filter((step) -> step.paymentId().equals(paymentId)).toList();
	}

	/** One charge at the bank for the hold's payments, one ticket, and both checks clean. */
	private void assertOneChargeOneTicket(Scene scene, HoldOutcome.Held held, String ticketId) {
		List<Payment> payments = paymentsOf(held.holdId());
		assertThat(payments).singleElement().satisfies((payment) -> {
			assertThat(payment.status()).isEqualTo(PaymentStatus.CAPTURED);
			assertThat(bankRow(payment.id())).hasValueSatisfying((row) -> {
				assertThat(row.status()).isEqualTo("CHARGED");
				assertThat(row.amountCoins()).isEqualTo(PRICE);
			});
		});
		assertThat(bankRowsOfShow(scene.id())).hasSize(1);
		List<TicketRow> tickets = TestShows.tickets(this.jdbc, scene.id());
		assertThat(tickets).singleElement().satisfies((ticket) -> {
			assertThat(ticket.id()).isEqualTo(ticketId);
			assertThat(ticket.paymentId()).isEqualTo(payments.getFirst().id());
		});
		MoneyCheckResult money = this.moneyCheck.check(scene.id());
		assertThat(money).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
		SeatCheckResult seatsResult = this.seatCheck.check(scene.seats());
		assertThat(seatsResult.clean()).isTrue();
	}

	private static void await(CyclicBarrier barrier) {
		try {
			barrier.await(30, TimeUnit.SECONDS);
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

}
