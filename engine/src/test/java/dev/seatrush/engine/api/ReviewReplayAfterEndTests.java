package dev.seatrush.engine.api;

import java.time.Duration;
import java.util.UUID;

import dev.seatrush.engine.bank.PretendBankOutbox;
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
 * Review of M5: an idempotency key's answer once the show has ended.
 *
 * <p>D12 and Section 5 ("Idempotency keys"): the same key and the same request, {@code done}, replays
 * the stored answer with {@code Idempotency-Replayed: true}; a key left {@code retryable} by a
 * {@code 202} resumes the work. Section 4 ("Payment with the staged timeout", item 5): a visitor who
 * waits before "Try again" finds the payment settled by the callback, and Try again returns that ticket.
 * The engine checks for an ended show before it looks at the key ({@code ShowsController.liveOrEnded},
 * called by {@code action} and {@code pay} before the claim), so once the show has ended both answer
 * {@code 410 show_ended} instead. A visitor's show ends soon after their purchase whenever the bots
 * have stopped (sold out, or 3:00): on the dev engine, about 27 s after the staged {@code 202}.
 *
 * <p>Both tests end the show the way a real show ends with the visitor done: the bots' 3:00 stop
 * (with no bots, the show's sale ends then), on the API tests' clock moved by hand, with a poll every
 * 20 s so that the page is never quiet.
 */
@ApiTest
class ReviewReplayAfterEndTests {

	@Value("${local.server.port}")
	private int apiPort;

	@Autowired
	private JsonMapper json;

	@Autowired
	private ManualWallClock wall;

	@Autowired
	private ShowService shows;

	@Autowired
	private PretendBankOutbox outbox;

	@Autowired
	private JdbcClient jdbc;

	private ApiClient api;

	@BeforeEach
	void noShowLeftOver() throws InterruptedException {
		this.api = new ApiClient(this.apiPort, this.json);
		for (LiveShow show : this.shows.running()) {
			show.endEarly(LiveShow.REPLACED);
		}
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (!this.shows.running().stream().allMatch((show) -> !show.saleOn())) {
			assertThat(System.nanoTime()).isLessThan(deadline);
			Thread.sleep(20);
		}
	}

	/** A pay request whose {@code 201} was lost, sent again with its key after the show ended. */
	@Test
	void aPaymentsStoredAnswerIsReplayedAfterTheShowEnds() throws Exception {
		ApiClient.Show show = this.api.create("review-replay-after-end-a");
		String holdId = holdTheSeat(show);
		String key = UUID.randomUUID().toString();
		String body = "{\"holdId\":\"" + holdId + "\",\"amountCoins\":48}";
		assertThat(this.api.post(show, "payments", body, key).status()).isEqualTo(202);
		ApiClient.Answer captured = this.api.post(show, "payments", body, key);
		assertThat(captured.status()).as(captured.body()).isEqualTo(201);

		JsonNode ended = endAtTheBotsStop(show);
		System.out.println("review: the show's end " + ended.path("result").path("endReason") + ", you.ticket "
				+ ended.path("you").path("ticket").path("ticketId"));

		ApiClient.Answer again = this.api.post(show, "payments", body, key);
		System.out.println("review: the same key after the end: " + again.status() + " "
				+ again.header("Idempotency-Replayed") + " " + again.body());
		assertThat(again.status()).as(again.body()).isEqualTo(201);
		assertThat(again.header("Idempotency-Replayed")).isEqualTo("true");
		assertThat(again.body()).isEqualTo(captured.body());
	}

	/**
	 * "Try again" after the callback captured the payment and the show ended: the key the {@code 202}
	 * left free must resume the work and return the ticket ({@code settledBy: "callback"}).
	 */
	@Test
	void tryAgainAfterTheCallbackAndTheShowsEndReturnsTheTicket() throws Exception {
		ApiClient.Show show = this.api.create("review-replay-after-end-b");
		String holdId = holdTheSeat(show);
		String key = UUID.randomUUID().toString();
		String body = "{\"holdId\":\"" + holdId + "\",\"amountCoins\":48}";
		ApiClient.Answer unknown = this.api.post(show, "payments", body, key);
		assertThat(unknown.status()).as(unknown.body()).isEqualTo(202);
		String paymentId = unknown.json().path("paymentId").asString();

		// The bank's callbacks for the staged charge are due 10 s after its late answer (real time here).
		long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
		while (!"CAPTURED".equals(paymentStatus(paymentId))) {
			assertThat(System.nanoTime()).as("the callback never captured the payment").isLessThan(deadline);
			this.outbox.deliverDue();
			Thread.sleep(500);
		}
		// The conductor looks at a paying hold once a second of show time.
		for (int step = 0; step < 3; step++) {
			this.wall.advanceMs(1_000);
			Thread.sleep(50);
			this.api.state(show, 0);
		}
		JsonNode ended = endAtTheBotsStop(show);
		System.out.println("review: the show's end " + ended.path("result").path("endReason") + ", you.payment "
				+ ended.path("you").path("payment"));
		assertThat(ended.path("you").path("payment").path("settledBy").asString()).isEqualTo("callback");

		ApiClient.Answer tryAgain = this.api.post(show, "payments", body, key);
		System.out.println("review: Try again after the end: " + tryAgain.status() + " " + tryAgain.body());
		assertThat(tryAgain.status()).as(tryAgain.body()).isEqualTo(201);
		assertThat(tryAgain.json().path("settledBy").asString()).isEqualTo("callback");
		assertThat(tryAgain.json().path("ticket").path("ticketId").asString())
			.isEqualTo(ended.path("you").path("ticket").path("ticketId").asString());
	}

	/** The doors, the turn, and a hold of seat 2. */
	private String holdTheSeat(ApiClient.Show show) throws InterruptedException {
		this.wall.advanceMs(3_000);
		this.api.awaitState(show, (state) -> state.path("phase").asString().equals("turn"));
		ApiClient.Answer hold = this.api.post(show, "holds", "{\"seatId\":2}");
		assertThat(hold.status()).as(hold.body()).isEqualTo(201);
		return hold.json().path("holdId").asString();
	}

	/** Moves the clock past the bots' 3:00 stop, polling every 20 s, until the show's result is in. */
	private JsonNode endAtTheBotsStop(ApiClient.Show show) throws InterruptedException {
		for (int step = 0; step < 10; step++) {
			this.wall.advanceMs(20_000);
			Thread.sleep(50);
			this.api.state(show, 0);
		}
		JsonNode ended = this.api.awaitState(show, (state) -> !state.path("result").isNull());
		assertThat(ended.path("phase").asString()).isEqualTo("ended");
		return ended;
	}

	private String paymentStatus(String paymentId) {
		return this.jdbc.sql("SELECT status FROM payments WHERE id = :id")
			.param("id", UUID.fromString(paymentId))
			.query(String.class)
			.single();
	}

}
