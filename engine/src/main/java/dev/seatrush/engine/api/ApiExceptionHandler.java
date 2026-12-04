package dev.seatrush.engine.api;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Writes the API's errors as problem details (D30): an {@link ApiProblem} as it is, and anything else
 * as {@code 500 internal_error} with an {@code errorId} that is also logged, without the request
 * (Section 11: no IPs, tokens, keys or visitor hashes in the log). Only for the API's own controllers:
 * Pretend Bank's routes answer in their own words.
 */
@RestControllerAdvice(basePackageClasses = ApiExceptionHandler.class)
class ApiExceptionHandler {

	/** The body of a {@code 404} for a path the API does not have, as the port filter writes it. */
	static final String NOT_FOUND_BODY = "{\"type\":\"about:blank\",\"title\":\"Not Found\",\"status\":404}";

	private static final Logger logger = LoggerFactory.getLogger(ApiExceptionHandler.class);

	private final ActionKeys keys;

	ApiExceptionHandler(ActionKeys keys) {
		this.keys = keys;
	}

	@ExceptionHandler(ApiProblem.class)
	ResponseEntity<String> problem(ApiProblem problem) {
		return this.keys.answer(problem).response();
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<String> failed(Exception ex) {
		String errorId = UUID.randomUUID().toString();
		logger.error("An API request failed: error {}", errorId, ex);
		return this.keys.answer(ApiProblem.internalError(errorId)).response();
	}

}
