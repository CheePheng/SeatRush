package dev.seatrush.engine.api;

import java.time.Duration;
import java.util.UUID;

import dev.seatrush.engine.show.LiveShow;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Idempotency keys once a show is over (D12, ARCHITECTURE.md Section 5; added after M5's review, whose
 * {@code ReviewReplayAfterEndTests} shows a payment's stored answer and "Try again" after the end).
 * The key decides before the show's step: a stored answer is replayed with
 * {@code Idempotency-Replayed: true}, the same key with another request is {@code 422}, and a new key
 * is {@code 410 show_ended}, which it keeps. A pay request's key left retryable by a {@code 202}
 * resumes its payment, but an over show takes no new payment and makes no new charge: while the show
 * is ending, its end waiting for that payment, "Try again" settles the charge the staged first call
 * made, and a new key for the hold makes no payment.
 */
@ApiTest
class ShowEndKeysTests {

	@Value("${local.server.port}")
	private int apiPort;

	@Autowired
	private JsonMapper json;

	@Autowired
	private ManualWallClock wall;

	@Autowired
	private ShowService shows;

	@Autowired
	private JdbcClient jdbc;

	private ApiClient api;

	@BeforeEach
	void noShowLeftOver() throws InterruptedException {
		this.api = new ApiClient(this.apiPort, this.json);
		// Shows other test classes of this context left running would take slots.
		for (LiveShow show : this.shows.running()) {
			show.endEarly(LiveShow.REPLACED);
		}
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (!this.shows.running().stream().allMatch((show) -> !show.saleOn())) {
			assertThat(System.nanoTime()).isLessThan(deadline);
			Thread.sleep(20);
		}
	}

	@Test
	void anActionsKeyKeepsItsAnswerOnceTheShowHasEnded() throws Exception {
		ApiClient.Show show = this.api.create("end-keys-visitor-a");
		this.wall.advanceMs(3_000);
		this.api.awaitState(show, (state) -> state.path("phase").asString().equals("turn"));
		String holdKey = UUID.randomUUID().toString();
		ApiClient.Answer hold = this.api.post(show, "holds", "{\"seatId\":2}", holdKey);
		assertThat(hold.status()).as(hold.body()).isEqualTo(201);
		String holdId = hold.json().path("holdId").asString();
		String leaveKey = UUID.randomUUID().toString();
		ApiClient.Answer leave = this.api.post(show, "leave", null, leaveKey);
		assertThat(leave.status()).as(leave.body()).isEqualTo(200);
		JsonNode ended = this.api.awaitState(show, (state) -> !state.path("result").isNull());
		assertThat(this.shows.find(UUID.fromString(show.showId()))).as("the show is kept as ended").isEmpty();

		ApiClient.Answer holdAgain = this.api.post(show, "holds", "{\"seatId\":2}", holdKey);
		ApiClient.Answer leaveAgain = this.api.post(show, "leave", null, leaveKey);
		ApiClient.Answer otherSeat = this.api.post(show, "holds", "{\"seatId\":3}", holdKey);
		String awayKey = UUID.randomUUID().toString();
		ApiClient.Answer away = this.api.post(show, "away", null, awayKey);
		ApiClient.Answer awayAgain = this.api.post(show, "away", null, awayKey);
		ApiClient.Answer pay = this.api.post(show, "payments", "{\"holdId\":\"" + holdId + "\",\"amountCoins\":48}");
		System.out.println("end keys: after the end (" + ended.path("result").path("endReason") + "): the hold's key "
				+ holdAgain.status() + " replayed " + holdAgain.header("Idempotency-Replayed") + "; leave's key "
				+ leaveAgain.status() + " replayed " + leaveAgain.header("Idempotency-Replayed")
				+ "; the hold's key for another seat " + otherSeat.status() + " " + otherSeat.code() + "; a new key: away "
				+ away.status() + " " + away.code() + ", again " + awayAgain.status() + " replayed "
				+ awayAgain.header("Idempotency-Replayed") + "; a new pay request " + pay.status() + " " + pay.code());

		assertThat(holdAgain.status()).isEqualTo(201);
		assertThat(holdAgain.header("Idempotency-Replayed")).isEqualTo("true");
		assertThat(holdAgain.body()).isEqualTo(hold.body());
		assertThat(leaveAgain.status()).isEqualTo(200);
		assertThat(leaveAgain.header("Idempotency-Replayed")).isEqualTo("true");
		assertThat(leaveAgain.body()).isEqualTo(leave.body());
		assertThat(otherSeat.status()).isEqualTo(422);
		assertThat(otherSeat.code()).isEqualTo("idempotency_key_reused");
		assertThat(away.status()).isEqualTo(410);
		assertThat(away.code()).isEqualTo("show_ended");
		assertThat(away.json().path("endReason").asString()).isEqualTo("visitor_left");
		assertThat(away.header("Idempotency-Replayed")).isNull();
		assertThat(awayAgain.status()).isEqualTo(410);
		assertThat(awayAgain.header("Idempotency-Replayed")).isEqualTo("true");
		assertThat(awayAgain.body()).isEqualTo(away.body());
		assertThat(pay.status()).isEqualTo(410);
		assertThat(pay.code()).isEqualTo("show_ended");
		assertThat(pay.json().path("endReason").asString()).isEqualTo("visitor_left");
		assertThat(payments(holdId)).as("payments for the hold").isZero();
	}

	@Test
	void tryAgainWhileTheShowEndsWithItsPaymentOpenSettlesTheChargeTheFirstCallMade() throws Exception {
		ApiClient.Show show = this.api.create("end-keys-visitor-b");
		this.wall.advanceMs(3_000);
		this.api.awaitState(show, (state) -> state.path("phase").asString().equals("turn"));
		ApiClient.Answer hold = this.api.post(show, "holds", "{\"seatId\":2}");
		assertThat(hold.status()).as(hold.body()).isEqualTo(201);
		String holdId = hold.json().path("holdId").asString();
		String key = UUID.randomUUID().toString();
		String body = "{\"holdId\":\"" + holdId + "\",\"amountCoins\":48}";
		ApiClient.Answer unknown = this.api.post(show, "payments", body, key);
		assertThat(unknown.status()).as(unknown.body()).isEqualTo(202);
		assertThat(unknown.json().path("staged").asBoolean()).isTrue();

		// The visitor leaves: the show ends, and its end waits for the open payment (no reconciler and no
		// callbacks run in the tests' contexts), keeping the seat's hold for it.
		assertThat(this.api.post(show, "leave", null).status()).isEqualTo(200);
		LiveShow ending = this.shows.find(UUID.fromString(show.showId())).orElseThrow();
		assertThat(ending.saleOn()).isFalse();
		ApiClient.Answer newKey = this.api.post(show, "payments", body);
		// The end waits for the open payment, so while it is open the show is still ending: Try again
		// comes during the end, not after it.
		String paymentId = unknown.json().path("paymentId").asString();
		boolean stillEnding = this.shows.find(UUID.fromString(show.showId())).isPresent()
				&& "UNKNOWN".equals(paymentStatus(paymentId));
		ApiClient.Answer tryAgain = this.api.post(show, "payments", body, key);
		ApiClient.Answer again = this.api.post(show, "payments", body, key);
		JsonNode ended = this.api.awaitState(show, (state) -> !state.path("result").isNull());
		JsonNode result = ended.path("result");
		System.out.println("end keys: while the show ended (still ending: " + stillEnding + "): a new key for the hold "
				+ newKey.status() + " " + newKey.code() + "; Try again with the 202's key " + tryAgain.status() + " "
				+ tryAgain.body() + "; again " + again.status() + " replayed " + again.header("Idempotency-Replayed")
				+ "; the result " + result);

		assertThat(stillEnding).as("the show was still ending when Try again came").isTrue();
		assertThat(newKey.status()).isEqualTo(410);
		assertThat(newKey.code()).isEqualTo("show_ended");
		assertThat(tryAgain.status()).as(tryAgain.body()).isEqualTo(201);
		assertThat(tryAgain.json().path("paymentId").asString()).isEqualTo(paymentId);
		assertThat(tryAgain.json().path("settledBy").asString()).isEqualTo("retry");
		assertThat(tryAgain.json().path("retryFoundCharge").asBoolean()).isTrue();
		assertThat(tryAgain.json().path("recoveredFromTimeout").asBoolean()).isTrue();
		assertThat(tryAgain.json().path("chargeCount").asInt()).isEqualTo(1);
		assertThat(tryAgain.json().path("ticket").path("seatId").asInt()).isEqualTo(2);
		assertThat(again.status()).isEqualTo(201);
		assertThat(again.header("Idempotency-Replayed")).isEqualTo("true");
		assertThat(again.body()).isEqualTo(tryAgain.body());
		assertThat(payments(holdId)).as("payments for the hold").isEqualTo(1);
		assertThat(result.path("endReason").asString()).isEqualTo("visitor_left");
		assertThat(result.path("sold").asInt()).isEqualTo(1);
		assertThat(result.path("secondTicketsRefused").asLong()).isZero();
		assertThat(result.path("chargedTwice").asLong()).isZero();
		assertThat(result.path("chargesWithoutTicketOrRefund").asLong()).isZero();
		assertThat(result.path("ticketsWithoutOneCharge").asLong()).isZero();
		assertThat(result.path("refunds").asLong()).isZero();
		assertThat(result.path("paymentsRetried").asLong()).isEqualTo(1);
		assertThat(result.path("checkComplete").asBoolean()).isTrue();
		assertThat(ended.path("you").path("ticket").path("ticketId").asString())
			.isEqualTo(tryAgain.json().path("ticket").path("ticketId").asString());
	}

	private String paymentStatus(String paymentId) {
		return this.jdbc.sql("SELECT status FROM payments WHERE id = :id")
			.param("id", UUID.fromString(paymentId))
			.query(String.class)
			.single();
	}

	private long payments(String holdId) {
		Long count = this.jdbc.sql("SELECT count(*) FROM payments WHERE hold_id = :holdId")
			.param("holdId", UUID.fromString(holdId))
			.query(Long.class)
			.single();
		return (count != null) ? count : -1;
	}

}
