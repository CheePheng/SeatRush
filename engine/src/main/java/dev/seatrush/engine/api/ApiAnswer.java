package dev.seatrush.engine.api;

import org.jspecify.annotations.Nullable;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * An answer of the API as it is sent, and as an idempotency key stores it (Section 5): the status
 * and the JSON body. Errors are {@code application/problem+json}; a stored answer sent again carries
 * {@code Idempotency-Replayed: true}.
 * @param retryAfterSeconds for {@code Retry-After}, on {@code 503} answers
 */
record ApiAnswer(int status, String body, boolean replayed, @Nullable Integer retryAfterSeconds) {

	static final MediaType PROBLEM_JSON = MediaType.parseMediaType("application/problem+json");

	ApiAnswer(int status, String body) {
		this(status, body, false, null);
	}

	/** Whether a key keeps this answer for good ({@code 2xx} and the engine's own {@code 4xx}), not a retry's. */
	boolean isFinal() {
		return this.status < 500;
	}

	ResponseEntity<String> response() {
		ResponseEntity.BodyBuilder builder = ResponseEntity.status(this.status)
			.contentType((this.status >= 400) ? PROBLEM_JSON : MediaType.APPLICATION_JSON);
		if (this.replayed) {
			builder.header("Idempotency-Replayed", "true");
		}
		if (this.retryAfterSeconds != null) {
			builder.header("Retry-After", String.valueOf(this.retryAfterSeconds));
		}
		return builder.body(this.body);
	}

}
