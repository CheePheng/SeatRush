package dev.seatrush.engine.payments;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.bank.PretendBankOutbox;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.SeatState;
import dev.seatrush.engine.seats.TestShows;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pretend Bank's callbacks (ARCHITECTURE.md 6.4): every event comes twice, and is recorded once; a
 * refund's event can come before its charge's. And a charge settled after its hold was lost is
 * refunded, exactly once.
 */
class CallbackTests extends PaymentTestSupport {

	private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

	/** Both copies of a charge's event, the only news of the charge the engine gets: one capture. */
	@Test
	void duplicateCallbacksCaptureOnce() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		PaymentAnswer first = pay(scene, 0, key(), held, true);
		assertThat(first.status()).isEqualTo(202);
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
		this.clock.advance(LATE_CHARGE_CALLBACK);
		List<PretendBankOutbox.Delivery> firstCopy = deliverDueFor(paymentId);
		this.clock.advance(Duration.ofSeconds(3));
		List<PretendBankOutbox.Delivery> secondCopy = deliverDueFor(paymentId);
		System.out.println("payments: duplicate callbacks: " + answers(firstCopy) + " then " + answers(secondCopy));
		assertThat(firstCopy).singleElement()
			.satisfies((delivery) -> assertThat(body(delivery.answer())).containsEntry("recorded", true)
				.containsEntry("payment", "captured")
				.containsEntry("settledBy", "callback"));
		assertThat(secondCopy).singleElement()
			.satisfies((delivery) -> assertThat(body(delivery.answer())).containsEntry("recorded", false));
		assertOneCapture(scene, paymentId);
	}

	/** The two copies of an event at the same moment: one is recorded and settles; the other finds it. */
	@Test
	void twoCopiesOfACallbackAtTheSameMomentCaptureOnce() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		PaymentAnswer first = pay(scene, 0, key(), held, true);
		assertThat(first.status()).isEqualTo(202);
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
		PretendBankOutbox.Event event = events(paymentId).getFirst();
		CyclicBarrier together = new CyclicBarrier(2);
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		List<CompletableFuture<HttpResponse<String>>> copies = new ArrayList<>();
		for (int copy = 0; copy < 2; copy++) {
			copies.add(CompletableFuture.supplyAsync(() -> {
				await(together);
				return post(event);
			}, executor));
		}
		List<Map<String, Object>> answers = new ArrayList<>();
		for (CompletableFuture<HttpResponse<String>> copy : copies) {
			HttpResponse<String> response = copy.get(15, TimeUnit.SECONDS);
			assertThat(response.statusCode()).isEqualTo(200);
			answers.add(body(response.body()));
		}
		System.out.println("payments: two copies at the same moment: " + answers);
		assertThat(answers).extracting((answer) -> answer.get("recorded")).containsExactlyInAnyOrder(true, false);
		assertOneCapture(scene, paymentId);
	}

	/**
	 * A refund's event before its charge's (6.4): the hold was lost, the retry's refund reached the
	 * bank but its answer did not come back, so the payment still owes its refund. The bank's refund
	 * event, due 2 s after the refund, comes before the charge's own event, due 10 s after the late
	 * answer; it finishes the refund. The charge's event, and every second copy, then change nothing.
	 */
	@Test
	void aRefundEventBeforeItsChargeEventEndsRefundedOnce() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		PaymentAnswer first = pay(scene, 0, key, held, true);
		assertThat(first.status()).isEqualTo(202);
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
		scene.wall().advanceMs(held.heldUntilMs());
		assertThat(this.seats.sweep(scene.seats())).containsExactly(2);
		this.bank.loseNextRefundAnswerOf(paymentId);

		PaymentAnswer retry = pay(scene, 0, key, held, false);
		System.out.println("payments: refund event first: the retry: " + retry);
		assertThat(retry.status()).isEqualTo(409);
		assertThat(body(retry)).containsEntry("code", "hold_expired");
		assertThat(refundStatus(body(retry))).isEqualTo("will_refund");
		assertThat(payment(paymentId).status()).isEqualTo(PaymentStatus.REFUND_DUE);

		List<PretendBankOutbox.Delivery> deliveries = new ArrayList<>();
		for (int step = 0; step < 12; step++) {
			this.clock.advance(Duration.ofSeconds(2));
			deliveries.addAll(deliverDueFor(paymentId));
		}
		System.out.println("payments: refund event first: deliveries in order: "
				+ deliveries.stream().map((delivery) -> delivery.event().kind() + "#" + delivery.copy() + " " + delivery.answer()).toList());
		assertThat(deliveries).extracting((delivery) -> delivery.event().kind() + "#" + delivery.copy())
			.containsExactly("charge.refunded#1", "charge.refunded#2", "charge.succeeded#1", "charge.succeeded#2");
		assertThat(body(deliveries.getFirst().answer())).containsEntry("recorded", true).containsEntry("payment", "refunded");
		for (PretendBankOutbox.Delivery later : deliveries.subList(1, deliveries.size())) {
			assertThat(body(later.answer())).containsEntry("payment", "refunded");
		}

		assertThat(payment(paymentId).status()).isEqualTo(PaymentStatus.REFUNDED);
		assertThat(count("SELECT count(*) FROM refunds WHERE payment_id = :id", Map.of("id", paymentId))).isEqualTo(1);
		assertThat(count("""
				SELECT count(*) FROM refunds r JOIN bank.refunds b ON b.id = r.bank_refund_id
				 WHERE r.payment_id = :id""", Map.of("id", paymentId))).isEqualTo(1);
		assertThat(count("SELECT count(*) FROM payment_events WHERE payment_id = :id", Map.of("id", paymentId)))
			.isEqualTo(2);
		assertThat(TestShows.tickets(this.jdbc, scene.id())).isEmpty();
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 0, 1, 0, 0, 0));
	}

	/**
	 * A capture after the hold was lost (D20): the hold ran out and was swept while the payment was
	 * unknown. The retry finds the charge, cannot sell the seat, and refunds at once: {@code REFUNDED},
	 * exactly one refund, and {@code 409 hold_expired} with {@code refund.status: "refunded"}.
	 */
	@Test
	void aCaptureAfterTheHoldWasSweptIsRefundedOnce() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		PaymentAnswer first = pay(scene, 0, key, held, true);
		assertThat(first.status()).isEqualTo(202);
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
		scene.wall().advanceMs(held.heldUntilMs());
		assertThat(this.seats.sweep(scene.seats())).containsExactly(2);

		PaymentAnswer retry = pay(scene, 0, key, held, false);
		System.out.println("payments: a capture after the hold was swept: " + retry);
		assertRefundedOnce(scene, paymentId, retry);
		assertThat(TestShows.seat(this.jdbc, scene.id(), 2).status()).isEqualTo(SeatState.FREE);
	}

	/** The same, with the seat taken by another buyer once the hold ran out, before any sweep. */
	@Test
	void aCaptureAfterAnotherBuyerTookTheSeatIsRefundedOnce() {
		Scene scene = scene(new Hall(1, 3), 2);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		PaymentAnswer first = pay(scene, 0, key, held, true);
		assertThat(first.status()).isEqualTo(202);
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
		scene.wall().advanceMs(held.heldUntilMs());
		hold(scene, 1, 2);

		PaymentAnswer retry = pay(scene, 0, key, held, false);
		System.out.println("payments: a capture after another buyer took the seat: " + retry);
		assertRefundedOnce(scene, paymentId, retry);
		assertThat(TestShows.seat(this.jdbc, scene.id(), 2).heldBy()).isEqualTo(scene.buyer(1));
	}

	private void assertRefundedOnce(Scene scene, UUID paymentId, PaymentAnswer retry) {
		assertThat(retry.status()).isEqualTo(409);
		Map<String, Object> problem = body(retry);
		assertThat(problem).containsEntry("code", "hold_expired").containsEntry("paymentId", paymentId.toString());
		assertThat(refundStatus(problem)).isEqualTo("refunded");
		Payment payment = payment(paymentId);
		assertThat(payment.status()).isEqualTo(PaymentStatus.REFUNDED);
		assertThat(payment.refundReason()).isEqualTo(RefundReason.HOLD_LOST);
		assertThat(payment.settledBy()).isEqualTo(SettledBy.RETRY);
		assertThat(count("SELECT count(*) FROM refunds WHERE payment_id = :id", Map.of("id", paymentId))).isEqualTo(1);
		assertThat(count("""
				SELECT count(*) FROM bank.refunds r JOIN bank.charges c ON c.id = r.charge_id WHERE c.key = :key""",
				Map.of("key", paymentId))).isEqualTo(1);
		assertThat(bankRow(paymentId)).hasValueSatisfying((row) -> assertThat(row.status()).isEqualTo("REFUNDED"));
		assertThat(TestShows.tickets(this.jdbc, scene.id())).isEmpty();
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 0, 1, 0, 0, 0));
	}

	private void assertOneCapture(Scene scene, UUID paymentId) {
		Payment payment = payment(paymentId);
		assertThat(payment.status()).isEqualTo(PaymentStatus.CAPTURED);
		assertThat(payment.settledBy()).isEqualTo(SettledBy.CALLBACK);
		assertThat(count("SELECT count(*) FROM payment_events WHERE payment_id = :id", Map.of("id", paymentId)))
			.isEqualTo(1);
		assertThat(TestShows.tickets(this.jdbc, scene.id())).singleElement()
			.satisfies((ticket) -> assertThat(ticket.paymentId()).isEqualTo(paymentId));
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	/** The key's events as the bank's sender would post them. */
	private List<PretendBankOutbox.Event> events(UUID key) {
		return this.jdbc.sql("""
				SELECT o.event_id, o.kind, o.charge_id, c.key, c.show_id, c.payer_ref, c.amount_coins, o.refund_id
				  FROM bank.outbox o JOIN bank.charges c ON c.id = o.charge_id
				 WHERE c.key = :key ORDER BY o.due_at""")
			.param("key", key)
			.query((rs, row) -> new PretendBankOutbox.Event(Objects.requireNonNull(rs.getObject("event_id", UUID.class)),
					rs.getString("kind"), Objects.requireNonNull(rs.getObject("charge_id", UUID.class)),
					Objects.requireNonNull(rs.getObject("key", UUID.class)), rs.getObject("show_id", UUID.class),
					rs.getString("payer_ref"), rs.getObject("amount_coins", Integer.class),
					rs.getObject("refund_id", UUID.class)))
			.list();
	}

	private HttpResponse<String> post(PretendBankOutbox.Event event) {
		try {
			HttpRequest request = HttpRequest
				.newBuilder(URI.create("http://127.0.0.1:" + this.bankConnector.localPort() + PretendBankOutbox.CALLBACK_PATH))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(this.json.writeValueAsString(event)))
				.build();
			return this.http.send(request, HttpResponse.BodyHandlers.ofString());
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static List<String> answers(List<PretendBankOutbox.Delivery> deliveries) {
		return deliveries.stream().map(PretendBankOutbox.Delivery::answer).toList();
	}

	private static void await(CyclicBarrier barrier) {
		try {
			barrier.await(15, TimeUnit.SECONDS);
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

}
