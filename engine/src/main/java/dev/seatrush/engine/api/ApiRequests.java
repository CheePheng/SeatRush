package dev.seatrush.engine.api;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Reading the API's requests (ARCHITECTURE.md Section 5): bodies of at most 2 KB, read as JSON
 * objects with only the fields a route takes, and the headers the engine reads. Anything else is
 * {@code 400 invalid_request}.
 */
final class ApiRequests {

	/** The largest body the API takes (the Worker refuses larger ones first). */
	static final int MAX_BODY_BYTES = 2_048;

	/** An idempotency key: the game sends a UUID; a structured-field string's quotes are taken off. */
	static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");

	/** The visitor's salted hash, as the Worker sets it ({@code X-Visitor}): hex or base64url. */
	static final Pattern VISITOR = Pattern.compile("[A-Za-z0-9_-]{8,128}");

	static final String IDEMPOTENCY_KEY = "Idempotency-Key";

	static final String VISITOR_HEADER = "X-Visitor";

	private ApiRequests() {
	}

	/** The body's bytes, at most {@value #MAX_BODY_BYTES}. */
	static byte[] body(HttpServletRequest request) {
		if (request.getContentLengthLong() > MAX_BODY_BYTES) {
			throw ApiProblem.invalidRequest("The body is over 2 KB.");
		}
		try (InputStream in = request.getInputStream()) {
			byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
			if (body.length > MAX_BODY_BYTES) {
				throw ApiProblem.invalidRequest("The body is over 2 KB.");
			}
			return body;
		}
		catch (IOException ex) {
			throw ApiProblem.invalidRequest("The body could not be read.");
		}
	}

	/**
	 * The body as a JSON object with no fields but {@code allowed}; an empty body is an empty object.
	 */
	static ObjectNode object(JsonMapper json, byte[] body, Set<String> allowed) {
		ObjectNode object;
		if (body.length == 0 || new String(body, java.nio.charset.StandardCharsets.UTF_8).isBlank()) {
			object = json.createObjectNode();
		}
		else {
			JsonNode node;
			try {
				node = json.readTree(body);
			}
			catch (JacksonException ex) {
				throw ApiProblem.invalidRequest("The body is not JSON.");
			}
			if (!(node instanceof ObjectNode read)) {
				throw ApiProblem.invalidRequest("The body is not a JSON object.");
			}
			object = read;
		}
		for (String field : object.propertyNames()) {
			if (!allowed.contains(field)) {
				throw ApiProblem.invalidRequest("Unknown field: " + field + ".");
			}
		}
		return object;
	}

	/** A whole-number field, required. */
	static int integer(ObjectNode body, String field) {
		JsonNode value = body.get(field);
		if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
			throw ApiProblem.invalidRequest(field + " must be a whole number.");
		}
		return value.intValue();
	}

	/** A UUID field, required. */
	static UUID uuid(ObjectNode body, String field) {
		JsonNode value = body.get(field);
		UUID parsed = (value != null && value.isString()) ? parseUuid(value.stringValue()) : null;
		if (parsed == null) {
			throw ApiProblem.invalidRequest(field + " must be an id.");
		}
		return parsed;
	}

	/** A text field, or null if it is missing or null. */
	static @Nullable String optionalText(ObjectNode body, String field) {
		JsonNode value = body.get(field);
		if (value == null || value.isNull()) {
			return null;
		}
		if (!value.isString()) {
			throw ApiProblem.invalidRequest(field + " must be text.");
		}
		return value.stringValue();
	}

	/** An id in its canonical form, or null. */
	static @Nullable UUID parseUuid(@Nullable String text) {
		if (text == null) {
			return null;
		}
		try {
			UUID id = UUID.fromString(text);
			return id.toString().equals(text.toLowerCase(java.util.Locale.ROOT)) ? id : null;
		}
		catch (IllegalArgumentException ex) {
			return null;
		}
	}

	/** The {@code Idempotency-Key} header, required on every {@code POST} under {@code /shows} (D12). */
	static String idempotencyKey(HttpServletRequest request) {
		String key = request.getHeader(IDEMPOTENCY_KEY);
		if (key == null || key.isBlank()) {
			throw ApiProblem.idempotencyKeyMissing();
		}
		key = key.strip();
		if (key.length() >= 2 && key.startsWith("\"") && key.endsWith("\"")) {
			key = key.substring(1, key.length() - 1);
		}
		if (!KEY.matcher(key).matches()) {
			throw ApiProblem.invalidRequest("The Idempotency-Key is not a key the API takes.");
		}
		return key;
	}

	/** The buyer token from {@code Authorization: Bearer ...}, or null. */
	static @Nullable String bearer(HttpServletRequest request) {
		String header = request.getHeader("Authorization");
		if (header == null || header.length() < 8 || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
			return null;
		}
		return header.substring(7).strip();
	}

	/** The visitor's salted hash ({@code X-Visitor}), which the Worker sets on every request. */
	static String visitor(HttpServletRequest request) {
		String visitor = request.getHeader(VISITOR_HEADER);
		if (visitor == null || !VISITOR.matcher(visitor).matches()) {
			throw ApiProblem.invalidRequest("The request has no visitor.");
		}
		return visitor;
	}

	/**
	 * The request's fields as hashed for its idempotency key: sorted, as JSON, so a retry that writes
	 * the same fields in another order or spacing is the same request (Section 5; M5 kept M3's choice
	 * not to hash the raw bytes).
	 */
	static String canonical(JsonMapper json, Map<String, Object> fields) {
		return json.writeValueAsString(new TreeMap<>(fields));
	}

}
