package dev.seatrush.engine.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An HTTP client for the API tests: talks to the engine directly, as the Durable Object does, so it
 * sends {@code X-Engine-Api: 1} itself, and {@code X-Visitor} on {@code POST /shows}.
 */
final class ApiClient {

	/** An answer: its status, headers and body, with the body read as JSON when it is JSON. */
	record Answer(int status, HttpHeaders headers, String body, JsonNode json) {

		String code() {
			return this.json.path("code").asString("");
		}

		@Nullable String header(String name) {
			return this.headers.firstValue(name).orElse(null);
		}

	}

	/**
	 * Checks a problem answer (Section 5, "Errors"): its status and {@code code}, its content type
	 * {@code application/problem+json}, and the problem's {@code type}. Shared by the API tests since
	 * M5's second review, which found three codes checked for their status and code only.
	 */
	static void assertCode(Answer answer, int status, String code) {
		assertThat(answer.status()).as(answer.body()).isEqualTo(status);
		assertThat(answer.code()).as(answer.body()).isEqualTo(code);
		assertThat(answer.header("Content-Type")).startsWith("application/problem+json");
		assertThat(answer.json().path("type").asString()).isEqualTo("/api/v1/problems/" + code);
	}

	/** A show the client created: its id, the visitor's buyer id and token. */
	record Show(String showId, String buyerId, String token, Answer created) {
	}

	private final HttpClient http = HttpClient.newBuilder()
		.version(HttpClient.Version.HTTP_1_1)
		.connectTimeout(Duration.ofSeconds(5))
		.build();

	private final int port;

	private final JsonMapper json;

	ApiClient(int port, JsonMapper json) {
		this.port = port;
		this.json = json;
	}

	/** {@code POST /api/v1/shows} for a visitor, with a new key. */
	Show create(String visitor) {
		return create(visitor, UUID.randomUUID().toString());
	}

	Show create(String visitor, String key) {
		Answer answer = createAnswer(visitor, key);
		if (answer.status() != 201) {
			throw new IllegalStateException("POST /shows answered " + answer.status() + " " + answer.body());
		}
		JsonNode body = answer.json();
		return new Show(body.path("showId").asString(), body.path("buyerId").asString(),
				body.path("buyerToken").asString(), answer);
	}

	Answer createAnswer(String visitor, String key) {
		return send(request("/api/v1/shows").header("X-Visitor", visitor)
			.header("Idempotency-Key", key)
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString("{}")));
	}

	/** {@code GET /api/v1/shows/{id}/state?since=}. */
	Answer state(Show show, long since) {
		return get("/api/v1/shows/" + show.showId() + "/state?since=" + since, show.token());
	}

	/**
	 * Polls the state, about every 20 ms of real time, until it matches; the show clock stays where the
	 * test put it. Each poll tells the show its page is alive.
	 */
	JsonNode awaitState(Show show, Predicate<JsonNode> until) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		Answer last = null;
		while (System.nanoTime() < deadline) {
			last = state(show, 0);
			if (last.status() == 200 && until.test(last.json())) {
				return last.json();
			}
			Thread.sleep(20);
		}
		throw new AssertionError("The state never matched; last: " + ((last != null) ? last.body() : "none"));
	}

	/** {@code POST} on a show route with the visitor's token and a new key. */
	Answer post(Show show, String route, @Nullable String body) {
		return post(show, route, body, UUID.randomUUID().toString());
	}

	Answer post(Show show, String route, @Nullable String body, @Nullable String key) {
		return post("/api/v1/shows/" + show.showId() + "/" + route, show.token(), key, body);
	}

	Answer post(String path, @Nullable String token, @Nullable String key, @Nullable String body) {
		HttpRequest.Builder request = request(path).header("Content-Type", "application/json")
			.POST((body != null) ? HttpRequest.BodyPublishers.ofString(body) : HttpRequest.BodyPublishers.noBody());
		if (token != null) {
			request.header("Authorization", "Bearer " + token);
		}
		if (key != null) {
			request.header("Idempotency-Key", key);
		}
		return send(request);
	}

	Answer get(String path, @Nullable String token) {
		HttpRequest.Builder request = request(path).GET();
		if (token != null) {
			request.header("Authorization", "Bearer " + token);
		}
		return send(request);
	}

	/** A request to the API's port with {@code X-Engine-Api: 1}, as the Durable Object sends it. */
	HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + this.port + path))
			.timeout(Duration.ofSeconds(30))
			.header("X-Engine-Api", "1");
	}

	Answer send(HttpRequest.Builder request) {
		try {
			HttpResponse<String> response = this.http.send(request.build(), HttpResponse.BodyHandlers.ofString());
			JsonNode body;
			try {
				body = this.json.readTree(response.body().isEmpty() ? "{}" : response.body());
			}
			catch (RuntimeException ex) {
				body = this.json.createObjectNode();
			}
			return new Answer(response.statusCode(), response.headers(), response.body(), body);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
		catch (java.io.IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
