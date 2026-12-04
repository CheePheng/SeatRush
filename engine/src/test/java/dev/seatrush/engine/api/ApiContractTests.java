package dev.seatrush.engine.api;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import dev.seatrush.engine.show.ManualWallClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * API v1's contract over HTTP (ARCHITECTURE.md Section 5, TASKS.md M5): every engine route, and every
 * error code of Section 5's table that the engine answers (the Worker's and the Durable Object's are
 * theirs: {@code forbidden_origin}, {@code rate_limited}, the visitor limits, {@code engine_asleep},
 * {@code engine_waking}, {@code closed_for_today}). The shows are small (one row of 4 seats, no bots) on
 * a clock the tests move by hand ({@link ApiTest}); every test here plays as one visitor, so each new
 * show ends the one before ({@code replaced}) and the show cap never gets in the way.
 */
@ApiTest
@ExtendWith(OutputCaptureExtension.class)
class ApiContractTests {

	static final String VISITOR = "contract-visitor-0001";

	static final Pattern IPV4 = Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b");

	@Value("${local.server.port}")
	private int apiPort;

	@Autowired
	private JsonMapper json;

	@Autowired
	private ManualWallClock wall;

	@Autowired
	private JdbcClient jdbc;

	private ApiClient api;

	@BeforeEach
	void client() {
		this.api = new ApiClient(this.apiPort, this.json);
	}

	/**
	 * A visitor's whole show over HTTP: create (and its replay), the doors, the turn, the suggested seat,
	 * a hold and its extension, the staged payment's {@code 202}, a release refused while it is open, the
	 * retry's {@code 201} (and its replay), the payment's status, the ticket in the state, leaving, an
	 * action after the end, and the result. Then the log of the whole show: no line per request, and no
	 * token, key, visitor hash or IP (but the once-per-start line of the first request's address).
	 */
	@Test
	void aVisitorsWholeShowOverHttp(CapturedOutput output) throws Exception {
		int logStart = output.getAll().length();
		String createKey = UUID.randomUUID().toString();
		ApiClient.Show show = this.api.create(VISITOR, createKey);
		JsonNode created = show.created().json();
		assertThat(show.token()).startsWith(show.buyerId() + ".");
		assertThat(created.path("seed").asLong()).isPositive();
		assertThat(created.path("settingsVersion").asInt()).isEqualTo(1);
		assertThat(created.path("state").path("phase").asString()).isEqualTo("doors");
		assertThat(created.path("state").path("nextPollMs").asInt()).isEqualTo(1_000);
		assertThat(created.path("state").path("cursor").asLong()).isZero();

		// The same key again: the stored answer, its token made again from the buyer id.
		ApiClient.Answer replay = this.api.createAnswer(VISITOR, createKey);
		assertThat(replay.status()).isEqualTo(201);
		assertThat(replay.header("Idempotency-Replayed")).isEqualTo("true");
		assertThat(replay.json().path("showId").asString()).isEqualTo(show.showId());
		assertThat(replay.json().path("buyerToken").asString()).isEqualTo(show.token());

		this.wall.advanceMs(3_000);
		JsonNode turn = this.api.awaitState(show, (state) -> state.path("phase").asString().equals("turn"));
		assertThat(turn.path("you").path("place").asInt()).isEqualTo(1);
		assertThat(turn.path("you").path("suggestedSeatId").asInt()).isEqualTo(2);
		assertThat(turn.path("you").path("turnEndsAtMs").asLong()).isEqualTo(123_000);
		assertThat(turn.path("queue").path("admitted").toString()).isEqualTo("[[3000,1]]");
		long cursor = turn.path("cursor").asLong();
		assertThat(cursor).isEqualTo(1);

		ApiClient.Answer hold = this.api.post(show, "holds", "{\"seatId\":2,\"fallback\":\"next_best\"}");
		assertThat(hold.status()).as(hold.body()).isEqualTo(201);
		String holdId = hold.json().path("holdId").asString();
		assertThat(hold.json().path("seatId").asInt()).isEqualTo(2);
		assertThat(hold.json().path("heldUntilMs").asLong()).isEqualTo(123_000);
		assertThat(hold.json().path("extensionsLeft").asInt()).isEqualTo(10);
		assertThat(hold.json().path("fellBack").asBoolean()).isFalse();
		JsonNode held = this.api.state(show, cursor).json();
		assertThat(held.path("phase").asString()).isEqualTo("held");
		assertThat(held.path("seats").path("changes").toString()).isEqualTo("[[3000,2,\"held\"]]");
		assertThat(held.path("cursor").asLong()).isEqualTo(2);
		assertThat(held.path("you").path("hold").path("holdId").asString()).isEqualTo(holdId);
		// From the newest cursor, nothing again.
		assertThat(this.api.state(show, 2).json().path("seats").path("changes").toString()).isEqualTo("[]");

		ApiClient.Answer extended = this.api.post(show, "holds/" + holdId + "/extend", null);
		assertThat(extended.status()).as(extended.body()).isEqualTo(200);
		assertThat(extended.json().path("heldUntilMs").asLong()).isEqualTo(243_000);
		assertThat(extended.json().path("extensionsLeft").asInt()).isEqualTo(9);

		String payKey = UUID.randomUUID().toString();
		String payBody = "{\"holdId\":\"" + holdId + "\",\"amountCoins\":48}";
		long started = System.nanoTime();
		ApiClient.Answer unknown = this.api.post(show, "payments", payBody, payKey);
		long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
		assertThat(unknown.status()).as(unknown.body()).isEqualTo(202);
		assertThat(unknown.json().path("status").asString()).isEqualTo("unknown");
		assertThat(unknown.json().path("reason").asString()).isEqualTo("bank_timeout");
		assertThat(unknown.json().path("staged").asBoolean()).isTrue();
		assertThat(unknown.json().path("heldUntilMs").asLong()).isEqualTo(243_000);
		assertThat(waitedMs).isGreaterThanOrEqualTo(4_000);
		String paymentId = unknown.json().path("paymentId").asString();
		JsonNode paying = this.api.state(show, 0).json();
		assertThat(paying.path("phase").asString()).isEqualTo("paying");
		assertThat(paying.path("you").path("payment").path("status").asString()).isEqualTo("unknown");
		assertThat(paying.path("you").path("payment").path("staged").asBoolean()).isTrue();

		ApiClient.Answer release = this.api.post(show, "holds/" + holdId + "/release", null);
		assertThat(release.status()).isEqualTo(409);
		assertThat(release.code()).isEqualTo("payment_in_progress");

		ApiClient.Answer captured = this.api.post(show, "payments", payBody, payKey);
		assertThat(captured.status()).as(captured.body()).isEqualTo(201);
		JsonNode ticket = captured.json().path("ticket");
		assertThat(captured.json().path("chargeCount").asInt()).isEqualTo(1);
		assertThat(captured.json().path("recoveredFromTimeout").asBoolean()).isTrue();
		assertThat(captured.json().path("settledBy").asString()).isEqualTo("retry");
		assertThat(captured.json().path("retryFoundCharge").asBoolean()).isTrue();
		assertThat(ticket.path("seatId").asInt()).isEqualTo(2);
		assertThat(ticket.path("row").asString()).isEqualTo("A");
		assertThat(ticket.path("number").asInt()).isEqualTo(2);
		ApiClient.Answer again = this.api.post(show, "payments", payBody, payKey);
		assertThat(again.status()).isEqualTo(201);
		assertThat(again.header("Idempotency-Replayed")).isEqualTo("true");
		assertThat(again.body()).isEqualTo(captured.body());

		ApiClient.Answer payment = this.api.get("/api/v1/shows/" + show.showId() + "/payments/" + paymentId,
				show.token());
		assertThat(payment.status()).isEqualTo(200);
		assertThat(payment.json().path("status").asString()).isEqualTo("captured");
		assertThat(payment.json().path("staged").asBoolean()).isTrue();
		assertThat(payment.json().path("settledBy").asString()).isEqualTo("retry");
		assertThat(payment.json().path("ticket").path("ticketId").asString())
			.isEqualTo(ticket.path("ticketId").asString());

		JsonNode done = this.api.state(show, 0).json();
		assertThat(done.path("phase").asString()).isEqualTo("done");
		assertThat(done.path("you").path("outcome").asString()).isEqualTo("ticket");
		assertThat(done.path("you").path("ticket").path("ticketId").asString())
			.isEqualTo(ticket.path("ticketId").asString());
		assertThat(done.path("you").path("payment").path("settledBy").asString()).isEqualTo("retry");
		assertThat(done.path("you").path("payment").path("retryFoundCharge").asBoolean()).isTrue();

		ApiClient.Answer leave = this.api.post(show, "leave", null);
		assertThat(leave.status()).isEqualTo(200);
		assertThat(leave.json().path("endReason").asString()).isEqualTo("visitor_left");
		ApiClient.Answer afterEnd = this.api.post(show, "away", null);
		assertThat(afterEnd.status()).isEqualTo(410);
		assertThat(afterEnd.code()).isEqualTo("show_ended");
		assertThat(afterEnd.json().path("endReason").asString()).isEqualTo("visitor_left");

		JsonNode ended = this.api.awaitState(show, (state) -> !state.path("result").isNull());
		JsonNode result = ended.path("result");
		System.out.println("api: the result over HTTP " + result);
		assertThat(ended.path("phase").asString()).isEqualTo("ended");
		assertThat(result.path("endReason").asString()).isEqualTo("visitor_left");
		assertThat(result.path("sold").asInt()).isEqualTo(1);
		assertThat(result.path("secondTicketsRefused").asLong()).isZero();
		assertThat(result.path("chargedTwice").asLong()).isZero();
		assertThat(result.path("chargesWithoutTicketOrRefund").asLong()).isZero();
		assertThat(result.path("ticketsWithoutOneCharge").asLong()).isZero();
		assertThat(result.path("outOfOrderAdmissions").asLong()).isZero();
		assertThat(result.path("checkComplete").asBoolean()).isTrue();
		assertThat(ended.path("you").path("ticket").path("ticketId").asString())
			.isEqualTo(ticket.path("ticketId").asString());

		// The log of the whole show, read back.
		List<String> lines = output.getAll().substring(logStart).lines().toList();
		String mac = show.token().substring(show.token().indexOf('.') + 1);
		List<String> logged = new ArrayList<>();
		for (String line : lines) {
			if (line.contains(" INFO ") || line.contains(" WARN ") || line.contains(" ERROR ")) {
				logged.add(line);
			}
			assertThat(line).doesNotContain(show.token(), mac, VISITOR, createKey, payKey, "/api/v1/shows");
			if (IPV4.matcher(line).find()) {
				assertThat(line).contains("The first API request since the engine started came from");
			}
		}
		System.out.println("api: " + logged.size() + " log lines during the show's " + "requests:");
		logged.forEach((line) -> System.out.println("api:   " + line));
		assertThat(logged).allSatisfy((line) -> assertThat(line).doesNotContain("GET ", "POST "));
	}

	/**
	 * Requests the engine refuses before any show logic: {@code show_not_found}, {@code unauthorized},
	 * {@code idempotency_key_missing}, {@code invalid_request} (the 2 KB limit with a hold that is taken
	 * at the limit), {@code engine_restarting}, {@code internal_error}, and {@code 404} for paths the API
	 * does not have, the load test's crowd routes included (no {@code loadtest} profile here).
	 */
	@Test
	void requestsThatAreRefusedBeforeTheShowActs() throws Exception {
		assertCode(this.api.get("/api/v1/shows/" + UUID.randomUUID() + "/state", "x.y"), 404, "show_not_found");
		assertCode(this.api.get("/api/v1/shows/not-a-show/state", null), 404, "show_not_found");

		ApiClient.Show first = this.api.create(VISITOR);
		String state = "/api/v1/shows/" + first.showId() + "/state";
		assertCode(this.api.get(state, null), 401, "unauthorized");
		assertCode(this.api.get(state, first.buyerId() + ".AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"), 401,
				"unauthorized");
		assertCode(this.api.get(state, "not-a-token"), 401, "unauthorized");
		// A second show for the same visitor ends the first; the first's token is not the second's.
		ApiClient.Show show = this.api.create(VISITOR);
		assertCode(this.api.get("/api/v1/shows/" + show.showId() + "/state", first.token()), 401, "unauthorized");
		JsonNode replaced = this.api.awaitState(first, (s) -> !s.path("result").isNull());
		assertThat(replaced.path("result").path("endReason").asString()).isEqualTo("replaced");

		assertCode(this.api.post(show, "skip", null, null), 400, "idempotency_key_missing");
		assertCode(this.api.post(show, "skip", null, "a key with spaces"), 400, "invalid_request");
		assertCode(this.api.createAnswer("no", UUID.randomUUID().toString()), 400, "invalid_request");
		this.wall.advanceMs(3_000);
		this.api.awaitState(show, (s) -> s.path("phase").asString().equals("turn"));
		assertCode(this.api.post(show, "holds", "{"), 400, "invalid_request");
		assertCode(this.api.post(show, "holds", "{\"seatId\":\"two\"}"), 400, "invalid_request");
		assertCode(this.api.post(show, "holds", "[2]"), 400, "invalid_request");
		assertCode(this.api.post(show, "holds", "{\"seatId\":2,\"colour\":\"red\"}"), 400, "invalid_request");
		// A body over 2 KB: a valid hold padded with whitespace to 2,049 bytes, refused for its size alone,
		// whether it gives its length or comes chunked (read up to one byte past the limit). At 2,048 bytes
		// the same hold is taken. (Changed after M5's review: the oversized body had an unknown field,
		// refused anyway, so the test passed with the size checks removed.)
		String hold = "{\"seatId\":2}";
		String padded = hold + " ".repeat(2_049 - hold.length());
		ApiClient.Answer sized = this.api.post(show, "holds", padded);
		ApiClient.Answer chunked = this.api.send(this.api.request("/api/v1/shows/" + show.showId() + "/holds")
			.header("Content-Type", "application/json")
			.header("Authorization", "Bearer " + show.token())
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.POST(HttpRequest.BodyPublishers
				.ofInputStream(() -> new ByteArrayInputStream(padded.getBytes(StandardCharsets.UTF_8)))));
		for (ApiClient.Answer oversized : List.of(sized, chunked)) {
			assertCode(oversized, 400, "invalid_request");
			assertThat(oversized.json().path("detail").asString()).isEqualTo("The body is over 2 KB.");
		}
		ApiClient.Answer atTheLimit = this.api.post(show, "holds", padded.substring(0, 2_048));
		assertThat(atTheLimit.status()).as(atTheLimit.body()).isEqualTo(201);
		assertThat(atTheLimit.json().path("seatId").asInt()).isEqualTo(2);
		assertCode(this.api.post(show, "holds", "{\"seatId\":99}"), 400, "invalid_request");
		assertCode(this.api.post(show, "holds", "{\"seatId\":2,\"fallback\":\"any\"}"), 400, "invalid_request");
		assertCode(this.api.post(show, "holds/not-a-hold/extend", null), 400, "invalid_request");
		assertCode(this.api.post(show, "payments", "{\"holdId\":\"x\",\"amountCoins\":48}"), 400, "invalid_request");
		assertCode(this.api.get("/api/v1/shows/" + show.showId() + "/payments/" + UUID.randomUUID(), show.token()),
				400, "invalid_request");
		assertCode(this.api.get("/api/v1/shows/" + show.showId() + "/state?since=-1", show.token()), 400,
				"invalid_request");

		// Another API version, or none: the engine is restarting, says when to try again.
		ApiClient.Answer otherVersion = this.api.send(HttpRequest
			.newBuilder(URI.create("http://127.0.0.1:" + this.apiPort + "/api/v1/shows/" + show.showId() + "/state"))
			.header("X-Engine-Api", "2")
			.header("Authorization", "Bearer " + show.token())
			.GET());
		assertCode(otherVersion, 503, "engine_restarting");
		assertThat(otherVersion.header("Retry-After")).isEqualTo("10");
		assertThat(otherVersion.json().path("retryAfterSeconds").asInt()).isEqualTo(10);
		assertThat(otherVersion.header("Content-Type")).startsWith("application/problem+json");
		ApiClient.Answer noVersion = this.api.send(HttpRequest
			.newBuilder(URI.create("http://127.0.0.1:" + this.apiPort + "/api/v1/shows/" + show.showId() + "/state"))
			.header("Authorization", "Bearer " + show.token())
			.GET());
		assertCode(noVersion, 503, "engine_restarting");

		ApiClient.Answer failed = this.api.post("/api/v1/test-only/fail", null, null, "{}");
		assertCode(failed, 500, "internal_error");
		assertThat(failed.json().path("errorId").asString()).isNotEmpty();

		for (ApiClient.Answer answer : List.of(this.api.post("/api/v1/test/crowds", null, null, "{}"),
				this.api.post("/api/v1/test/crowds/" + show.showId() + "/buyers", null, null, "{}"),
				this.api.get("/api/v1/nothing-here", null), this.api.get("/api/v1/shows", null))) {
			assertThat(answer.status()).as(answer.body()).isEqualTo(404);
			assertThat(answer.header("Content-Type")).startsWith("application/problem+json");
		}
		assertThat(this.api.post(show, "leave", null).status()).isEqualTo(200);
	}

	/**
	 * Actions at the wrong step, or that lose: {@code not_your_turn}, {@code not_in_queue},
	 * {@code no_extensions_left}, {@code seat_taken} (with {@code nextBest}), {@code sold_out},
	 * {@code already_holding}, {@code idempotency_key_reused}, {@code amount_mismatch} and
	 * {@code hold_expired}. Other buyers' holds are planted in the seat rows, past the seat service.
	 */
	@Test
	void actionsAtTheWrongStepOrThatLose() throws Exception {
		ApiClient.Show show = this.api.create(VISITOR);
		assertCode(this.api.post(show, "holds", "{\"seatId\":2}"), 409, "not_your_turn");
		assertCode(this.api.post(show, "turn/extend", null), 409, "not_your_turn");
		this.wall.advanceMs(3_000);
		this.api.awaitState(show, (s) -> s.path("phase").asString().equals("turn"));
		assertCode(this.api.post(show, "skip", null), 409, "not_in_queue");
		for (int left = 9; left >= 0; left--) {
			ApiClient.Answer extended = this.api.post(show, "turn/extend", null);
			assertThat(extended.status()).as(extended.body()).isEqualTo(200);
			assertThat(extended.json().path("extensionsLeft").asInt()).isEqualTo(left);
		}
		assertCode(this.api.post(show, "turn/extend", null), 409, "no_extensions_left");

		UUID other = plantBuyer(show.showId());
		plantHold(show.showId(), 2, other);
		ApiClient.Answer taken = this.api.post(show, "holds", "{\"seatId\":2}");
		assertCode(taken, 409, "seat_taken");
		assertThat(taken.json().path("nextBest").asInt()).isEqualTo(3);
		for (int seat : new int[] { 1, 3, 4 }) {
			plantHold(show.showId(), seat, plantBuyer(show.showId()));
		}
		assertCode(this.api.post(show, "holds", "{\"seatId\":1}"), 409, "sold_out");
		this.jdbc.sql("""
				UPDATE seats SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL
				 WHERE show_id = :showId""").param("showId", UUID.fromString(show.showId())).update();

		String key = UUID.randomUUID().toString();
		ApiClient.Answer hold = this.api.post(show, "holds", "{\"seatId\":3}", key);
		assertThat(hold.status()).as(hold.body()).isEqualTo(201);
		String holdId = hold.json().path("holdId").asString();
		assertCode(this.api.post(show, "holds", "{\"seatId\":4}"), 409, "already_holding");
		assertCode(this.api.post(show, "holds/" + holdId + "/release", null, key), 422, "idempotency_key_reused");
		assertCode(this.api.post(show, "holds", "{\"seatId\":4}", key), 422, "idempotency_key_reused");
		assertCode(this.api.post(show, "payments", "{\"holdId\":\"" + holdId + "\",\"amountCoins\":47}"), 422,
				"amount_mismatch");

		// The hold's time runs out (moved in steps, with a poll after each, so the page is not quiet).
		for (int step = 0; step < 5; step++) {
			this.wall.advanceMs(25_000);
			this.api.state(show, 0);
		}
		assertCode(this.api.post(show, "holds/" + holdId + "/extend", null), 409, "hold_expired");
		assertThat(this.api.post(show, "leave", null).status()).isEqualTo(200);
	}

	/**
	 * The two routes whose success the other tests do not reach: {@code skip} ({@code 200 { speed: 8 }},
	 * from the queue: every seat is planted as held before the doors, so the gate, which admits only
	 * while free seats outnumber the buyers choosing, keeps the visitor waiting) and {@code release}
	 * ({@code 200 { seatId }}, then a new turn).
	 */
	@Test
	void skippingTheWaitAndReleasingASeat() throws Exception {
		ApiClient.Show show = this.api.create(VISITOR);
		for (int seat = 1; seat <= 4; seat++) {
			// One buyer each: a buyer holds one seat at a time (seats_one_hold_per_buyer).
			plantHold(show.showId(), seat, plantBuyer(show.showId()));
		}
		this.wall.advanceMs(3_000);
		JsonNode queued = this.api.awaitState(show, (s) -> s.path("phase").asString().equals("queue"));
		assertThat(queued.path("you").path("place").asInt()).isEqualTo(1);
		assertThat(queued.path("you").path("ahead").asInt()).isZero();
		ApiClient.Answer skip = this.api.post(show, "skip", null);
		assertThat(skip.status()).as(skip.body()).isEqualTo(200);
		assertThat(skip.json().path("speed").asInt()).isEqualTo(8);
		assertThat(this.api.state(show, 0).json().path("speed").asInt()).isEqualTo(8);

		this.jdbc.sql("""
				UPDATE seats SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL
				 WHERE show_id = :showId""").param("showId", UUID.fromString(show.showId())).update();
		// The gate reads the seats at least every 250 ms of show time: a little more show time.
		this.wall.advanceMs(300);
		JsonNode turn = this.api.awaitState(show, (s) -> s.path("phase").asString().equals("turn"));
		assertThat(turn.path("speed").asInt()).as("the fast-forward ends with the turn").isEqualTo(1);
		ApiClient.Answer hold = this.api.post(show, "holds", "{\"seatId\":3}");
		assertThat(hold.status()).as(hold.body()).isEqualTo(201);
		ApiClient.Answer released = this.api.post(show, "holds/" + hold.json().path("holdId").asString() + "/release",
				null);
		assertThat(released.status()).as(released.body()).isEqualTo(200);
		assertThat(released.json().path("seatId").asInt()).isEqualTo(3);
		JsonNode again = this.api.state(show, 0).json();
		assertThat(again.path("phase").asString()).isEqualTo("turn");
		assertThat(again.path("you").path("hold").isNull()).isTrue();
		assertThat(this.api.post(show, "leave", null).status()).isEqualTo(200);
	}

	/**
	 * Codes of the pay request: the same key while its first request still waits for the bank
	 * ({@code request_in_progress}), and a payment the database refuses a ticket for, refunded
	 * ({@code payment_refunded}: a second hold planted past the seat service for a buyer who has a ticket).
	 */
	@Test
	void payingCodes() throws Exception {
		ApiClient.Show show = this.api.create(VISITOR);
		this.wall.advanceMs(3_000);
		this.api.awaitState(show, (s) -> s.path("phase").asString().equals("turn"));
		ApiClient.Answer hold = this.api.post(show, "holds", "{\"seatId\":2}");
		String holdId = hold.json().path("holdId").asString();
		String key = UUID.randomUUID().toString();
		String body = "{\"holdId\":\"" + holdId + "\",\"amountCoins\":48}";
		CompletableFuture<ApiClient.Answer> first = CompletableFuture
			.supplyAsync(() -> this.api.post(show, "payments", body, key));
		awaitPaymentFor(holdId);
		assertCode(this.api.post(show, "payments", body, key), 409, "request_in_progress");
		assertThat(first.get(30, TimeUnit.SECONDS).status()).isEqualTo(202);
		assertThat(this.api.post(show, "payments", body, key).status()).isEqualTo(201);

		UUID second = UUID.randomUUID();
		this.jdbc.sql("""
				UPDATE seats SET status = 'HELD', hold_id = :holdId, held_by = :buyerId, held_until_ms = 999999999,
				                 hold_extensions = 0
				 WHERE show_id = :showId AND seat_id = 3 AND status = 'FREE'""")
			.param("holdId", second)
			.param("buyerId", UUID.fromString(show.buyerId()))
			.param("showId", UUID.fromString(show.showId()))
			.update();
		ApiClient.Answer refunded = this.api.post(show, "payments",
				"{\"holdId\":\"" + second + "\",\"amountCoins\":48}");
		assertCode(refunded, 409, "payment_refunded");
		assertThat(refunded.json().path("refund").path("status").asString()).isIn("refunded", "will_refund");
		assertThat(this.api.post(show, "leave", null).status()).isEqualTo(200);
	}

	/**
	 * {@code shared/state.example.json}, the example the page's tests read (Section 12), has the shape of
	 * a real answer: the same fields at every level where both have an object, and the same kinds of
	 * values in the stream's arrays.
	 */
	@Test
	void theSharedStateExampleHasTheShapeOfARealAnswer() throws Exception {
		Path file = Path.of(System.getProperty("seatrush.main.resources", "src/main/resources"))
			.resolve("../../../../shared/state.example.json")
			.normalize();
		assertThat(file).isRegularFile();
		JsonNode example = this.json.readTree(Files.readString(file, StandardCharsets.UTF_8));

		ApiClient.Show show = this.api.create(VISITOR);
		this.wall.advanceMs(3_000);
		this.api.awaitState(show, (s) -> s.path("phase").asString().equals("turn"));
		String holdId = this.api.post(show, "holds", "{\"seatId\":2}").json().path("holdId").asString();
		String unknownKey = UUID.randomUUID().toString();
		ApiClient.Answer unknown = this.api.post(show, "payments",
				"{\"holdId\":\"" + holdId + "\",\"amountCoins\":48}", unknownKey);
		assertThat(unknown.status()).isEqualTo(202);
		JsonNode paying = this.api.state(show, 0).json();
		assertThat(paying.path("phase").asString()).isEqualTo("paying");
		List<String> differences = new ArrayList<>();
		compare("", example, paying, differences);
		assertThat(differences).as("the example against a real answer").isEmpty();
		assertThat(example.path("seats").path("changes").isArray()).isTrue();
		// Settled before the show ends, so its end does not wait for a reconciler this context does not run.
		assertThat(this.api.post(show, "payments", "{\"holdId\":\"" + holdId + "\",\"amountCoins\":48}",
				unknownKey).status()).isEqualTo(201);
		assertThat(this.api.post(show, "leave", null).status()).isEqualTo(200);
	}

	/** Records where two answers differ in shape: fields, the kinds of values, and arrays' entries. */
	static void compare(String path, JsonNode expected, JsonNode actual, List<String> differences) {
		if (expected.isNull() || actual.isNull()) {
			return;
		}
		if (expected.isObject() && actual.isObject()) {
			Set<String> want = new TreeSet<>(expected.propertyNames());
			Set<String> got = new TreeSet<>(actual.propertyNames());
			if (!want.equals(got)) {
				differences.add(path + ": fields " + want + " against " + got);
				return;
			}
			for (String field : want) {
				compare(path + "." + field, expected.get(field), actual.get(field), differences);
			}
			return;
		}
		if (expected.isArray() && actual.isArray()) {
			if (!expected.isEmpty() && !actual.isEmpty()) {
				compare(path + "[0]", expected.get(0), actual.get(0), differences);
			}
			return;
		}
		boolean sameKind = (expected.isNumber() && actual.isNumber()) || (expected.isString() && actual.isString())
				|| (expected.isBoolean() && actual.isBoolean());
		if (!sameKind) {
			differences.add(path + ": " + expected.getNodeType() + " against " + actual.getNodeType());
		}
	}

	private static void assertCode(ApiClient.Answer answer, int status, String code) {
		assertThat(answer.status()).as(answer.body()).isEqualTo(status);
		assertThat(answer.code()).as(answer.body()).isEqualTo(code);
		assertThat(answer.header("Content-Type")).startsWith("application/problem+json");
		assertThat(answer.json().path("type").asString()).isEqualTo("/api/v1/problems/" + code);
	}

	/** Waits until the pay request has recorded its payment, so it holds its key. */
	private void awaitPaymentFor(String holdId) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (System.nanoTime() < deadline) {
			Long count = this.jdbc.sql("SELECT count(*) FROM payments WHERE hold_id = :holdId")
				.param("holdId", UUID.fromString(holdId))
				.query(Long.class)
				.single();
			if (count != null && count > 0) {
				return;
			}
			Thread.sleep(20);
		}
		throw new AssertionError("No payment for hold " + holdId);
	}

	/** Another buyer of the show, planted in {@code buyers}: someone whose holds the visitor meets. */
	private UUID plantBuyer(String showId) {
		UUID buyer = UUID.randomUUID();
		this.jdbc.sql("INSERT INTO buyers (id, show_id, kind, arrived_at_ms) VALUES (:id, :showId, 'BOT', 0)")
			.param("id", buyer)
			.param("showId", UUID.fromString(showId))
			.update();
		return buyer;
	}

	/** A hold of that buyer's on a free seat, planted in the seat row, with plenty of time left. */
	private void plantHold(String showId, int seatId, UUID buyerId) {
		int planted = this.jdbc.sql("""
				UPDATE seats SET status = 'HELD', hold_id = :holdId, held_by = :buyerId, held_until_ms = 999999999,
				                 hold_extensions = 0
				 WHERE show_id = :showId AND seat_id = :seatId AND status = 'FREE'""")
			.param("holdId", UUID.randomUUID())
			.param("buyerId", buyerId)
			.param("showId", UUID.fromString(showId))
			.param("seatId", seatId)
			.update();
		assertThat(planted).isEqualTo(1);
	}

}
