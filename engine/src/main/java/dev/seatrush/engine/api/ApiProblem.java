package dev.seatrush.engine.api;

import java.util.LinkedHashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/**
 * An error answer of the API: RFC 9457 problem details with a stable {@code code} (ARCHITECTURE.md
 * Section 5, D30), thrown by the API's code and written by {@link ApiExceptionHandler}. The game
 * switches on {@code code} only. {@code 429} and {@code 503} also carry {@code Retry-After} and
 * {@code retryAfterSeconds}.
 */
public final class ApiProblem extends RuntimeException {

	private final int status;

	private final String code;

	private final String title;

	private final String detail;

	private final Map<String, Object> extra = new LinkedHashMap<>();

	private final @Nullable Integer retryAfterSeconds;

	ApiProblem(int status, String code, String title, String detail, @Nullable Integer retryAfterSeconds) {
		super(code + ": " + detail);
		this.status = status;
		this.code = code;
		this.title = title;
		this.detail = detail;
		this.retryAfterSeconds = retryAfterSeconds;
	}

	ApiProblem(int status, String code, String title, String detail) {
		this(status, code, title, detail, null);
	}

	/** Adds a field to the body, such as {@code nextBest} or {@code endReason}. */
	ApiProblem with(String field, @Nullable Object value) {
		this.extra.put(field, value);
		return this;
	}

	public int status() {
		return this.status;
	}

	public String code() {
		return this.code;
	}

	public @Nullable Integer retryAfterSeconds() {
		return this.retryAfterSeconds;
	}

	/** The body, in Section 5's order. */
	Map<String, Object> body() {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("type", "/api/v1/problems/" + this.code);
		body.put("title", this.title);
		body.put("status", this.status);
		body.put("detail", this.detail);
		body.put("code", this.code);
		body.putAll(this.extra);
		if (this.retryAfterSeconds != null) {
			body.put("retryAfterSeconds", this.retryAfterSeconds);
		}
		return body;
	}

	// Section 5's codes that the engine answers.

	static ApiProblem invalidRequest(String detail) {
		return new ApiProblem(400, "invalid_request", "Invalid request", detail);
	}

	static ApiProblem idempotencyKeyMissing() {
		return new ApiProblem(400, "idempotency_key_missing", "Idempotency key missing",
				"Every POST under /shows needs an Idempotency-Key header.");
	}

	static ApiProblem unauthorized() {
		return new ApiProblem(401, "unauthorized", "Unauthorized", "The buyer token is missing or wrong.");
	}

	static ApiProblem showNotFound() {
		return new ApiProblem(404, "show_not_found", "Show not found",
				"No such show: it never existed, or the server has restarted since.");
	}

	static ApiProblem notInQueue(String detail) {
		return new ApiProblem(409, "not_in_queue", "Not in the queue", detail);
	}

	static ApiProblem notYourTurn(String detail) {
		return new ApiProblem(409, "not_your_turn", "Not your turn", detail);
	}

	static ApiProblem seatTaken(int nextBest) {
		return new ApiProblem(409, "seat_taken", "Seat taken", "Another buyer holds or bought this seat.")
			.with("nextBest", nextBest);
	}

	static ApiProblem alreadyHolding() {
		return new ApiProblem(409, "already_holding", "Already holding",
				"You already hold a seat, or have a ticket.");
	}

	static ApiProblem soldOut() {
		return new ApiProblem(409, "sold_out", "Sold out", "No seat is free.");
	}

	static ApiProblem holdExpired() {
		return new ApiProblem(409, "hold_expired", "Hold expired",
				"Your hold ran out, so the seat went back on sale.");
	}

	static ApiProblem paymentInProgress() {
		return new ApiProblem(409, "payment_in_progress", "Payment in progress",
				"This hold has a payment the bank may still take, so it cannot be released.");
	}

	static ApiProblem noExtensionsLeft() {
		return new ApiProblem(409, "no_extensions_left", "No extensions left", "Every extension has been used.");
	}

	static ApiProblem requestInProgress() {
		return new ApiProblem(409, "request_in_progress", "Request in progress",
				"The same request is still being processed. Try again in a second.");
	}

	static ApiProblem showEnded(@Nullable String endReason) {
		return new ApiProblem(410, "show_ended", "Show ended", "This show has ended.").with("endReason", endReason);
	}

	static ApiProblem idempotencyKeyReused() {
		return new ApiProblem(422, "idempotency_key_reused", "Idempotency key reused",
				"This key was already used for a different request.");
	}

	static ApiProblem engineRestarting(int retryAfterSeconds) {
		return new ApiProblem(503, "engine_restarting", "Engine restarting",
				"The server speaks another version of the API and is restarting.", retryAfterSeconds);
	}

	static ApiProblem serverFull(int running, int max, int retryAfterSeconds) {
		return new ApiProblem(503, "server_full", "Server full", "Every show slot is taken. Try again shortly.",
				retryAfterSeconds)
			.with("running", running)
			.with("max", max);
	}

	static ApiProblem internalError(String errorId) {
		return new ApiProblem(500, "internal_error", "Internal error", "Something went wrong. Try again.")
			.with("errorId", errorId);
	}

}
