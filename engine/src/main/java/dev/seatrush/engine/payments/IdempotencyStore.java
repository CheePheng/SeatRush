package dev.seatrush.engine.payments;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import org.jspecify.annotations.Nullable;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Idempotency keys (ARCHITECTURE.md Section 5, D12), stored in {@code idempotency_records}: one row
 * per scope (the buyer for show actions) and key, with the request's method and path, a hash of
 * the request, a state, and once final, the answer to replay.
 *
 * <p>A request claims its key: it inserts the row {@code in_progress}, or takes over a
 * {@code retryable} row, or an {@code in_progress} row whose claim has run out, if the request is
 * the same. A claim has a token, and only the holder of the token can finish the row, so a request
 * whose claim was taken over (it ran longer than its claim) cannot overwrite the new owner's answer.
 * Final answers set the row {@code done}; every other answer (a {@code 202}, a {@code 5xx}) sets it
 * {@code retryable}, so the next try resumes the work instead of meeting
 * {@code 409 request_in_progress}.
 *
 * <p>Claims are single statements, each its own transaction; {@link #retryable} and
 * {@link #setResource} also run inside a caller's transaction. Times are wall-clock ms.
 */
@Repository
public class IdempotencyStore {

	/** What claiming a key ended with. */
	public sealed interface Claim {

		/**
		 * The request holds the key until {@code claimedUntil}.
		 * @param resourceId what an earlier request with the key made (for a payment, the payment's
		 * id), if anything
		 * @param resumed whether the key was used before (the row was retryable, or its claim had run out)
		 */
		record Owned(String scope, String key, UUID token, @Nullable UUID resourceId, boolean resumed)
				implements Claim {
		}

		/** The key's final answer, to replay. */
		record Replay(int status, String body) implements Claim {
		}

		/** Another request holds the key: {@code 409 request_in_progress}. */
		record InProgress() implements Claim {
		}

		/** The key was used for a different request: {@code 422 idempotency_key_reused}. */
		record Reused() implements Claim {
		}

	}

	static final String INSERT = """
			INSERT INTO idempotency_records (scope, key, method_path, request_hash, state, claimed_until, claim_token)
			VALUES (:scope, :key, :methodPath, :requestHash, 'in_progress', :claimedUntil, :token)
			ON CONFLICT (scope, key) DO NOTHING""";

	static final String READ = """
			SELECT method_path, request_hash, state, claimed_until, response_status, response_body
			  FROM idempotency_records WHERE scope = :scope AND key = :key""";

	/** Takes over a retryable row, or one whose claim has run out, for the same request. */
	static final String TAKE_OVER = """
			UPDATE idempotency_records
			   SET state = 'in_progress', claimed_until = :claimedUntil, claim_token = :token
			 WHERE scope = :scope AND key = :key AND method_path = :methodPath AND request_hash = :requestHash
			   AND (state = 'retryable' OR (state = 'in_progress' AND claimed_until <= :nowWallMs))
			RETURNING resource_id""";

	static final String DONE = """
			UPDATE idempotency_records
			   SET state = 'done', response_status = :status, response_body = :body,
			       claimed_until = NULL, claim_token = NULL
			 WHERE scope = :scope AND key = :key AND claim_token = :token""";

	static final String RETRYABLE = """
			UPDATE idempotency_records SET state = 'retryable', claimed_until = NULL, claim_token = NULL
			 WHERE scope = :scope AND key = :key AND claim_token = :token""";

	static final String RESOURCE = """
			UPDATE idempotency_records SET resource_id = :resourceId
			 WHERE scope = :scope AND key = :key AND claim_token = :token""";

	private final JdbcClient jdbc;

	private final Clock clock;

	private final PaymentSettings settings;

	public IdempotencyStore(JdbcClient jdbc, Clock clock, PaymentSettings settings) {
		this.jdbc = jdbc;
		this.clock = clock;
		this.settings = settings;
	}

	/**
	 * Claims the key for a request.
	 * @param methodPath the request's method and path, such as {@code POST /api/v1/shows/{id}/payments}
	 * @param requestHash {@link #hash} of the request
	 */
	public Claim claim(String scope, String key, String methodPath, String requestHash) {
		// A row can change between the statements; a few rounds settle it.
		for (int round = 0; round < 5; round++) {
			long now = this.clock.millis();
			long claimedUntil = now + this.settings.claimFor().toMillis();
			UUID token = UUID.randomUUID();
			int inserted = this.jdbc.sql(INSERT)
				.param("scope", scope)
				.param("key", key)
				.param("methodPath", methodPath)
				.param("requestHash", requestHash)
				.param("claimedUntil", claimedUntil)
				.param("token", token)
				.update();
			if (inserted == 1) {
				return new Claim.Owned(scope, key, token, null, false);
			}
			Optional<Row> row = this.jdbc.sql(READ)
				.param("scope", scope)
				.param("key", key)
				.query((rs, n) -> new Row(rs.getString("method_path"), rs.getString("request_hash"),
						rs.getString("state"), rs.getObject("claimed_until", Long.class),
						rs.getObject("response_status", Integer.class), rs.getString("response_body")))
				.optional();
			if (row.isEmpty()) {
				continue;
			}
			Row found = row.get();
			if (!found.methodPath().equals(methodPath) || !found.requestHash().equals(requestHash)) {
				return new Claim.Reused();
			}
			if ("done".equals(found.state()) && found.responseStatus() != null && found.responseBody() != null) {
				return new Claim.Replay(found.responseStatus(), found.responseBody());
			}
			if ("in_progress".equals(found.state()) && found.claimedUntil() != null && found.claimedUntil() > now) {
				return new Claim.InProgress();
			}
			Optional<Optional<UUID>> taken = this.jdbc.sql(TAKE_OVER)
				.param("claimedUntil", claimedUntil)
				.param("token", token)
				.param("scope", scope)
				.param("key", key)
				.param("methodPath", methodPath)
				.param("requestHash", requestHash)
				.param("nowWallMs", now)
				.query((rs, n) -> Optional.ofNullable(rs.getObject("resource_id", UUID.class)))
				.optional();
			if (taken.isPresent()) {
				return new Claim.Owned(scope, key, token, taken.get().orElse(null), true);
			}
		}
		return new Claim.InProgress();
	}

	/**
	 * Stores the final answer, so later requests with the key replay it.
	 * @return false if the claim was taken over, and the answer was not stored
	 */
	public boolean done(Claim.Owned claim, int status, String body) {
		return this.jdbc.sql(DONE)
			.param("status", status)
			.param("body", body)
			.param("scope", claim.scope())
			.param("key", claim.key())
			.param("token", claim.token())
			.update() == 1;
	}

	/**
	 * Leaves the key free for a retry, which resumes the work. Joins the caller's transaction, if
	 * there is one.
	 * @return false if the claim was taken over
	 */
	public boolean retryable(Claim.Owned claim) {
		return this.jdbc.sql(RETRYABLE)
			.param("scope", claim.scope())
			.param("key", claim.key())
			.param("token", claim.token())
			.update() == 1;
	}

	/**
	 * Records what the request made (a payment's id), so a retry with the key finds it. Joins the
	 * caller's transaction, if there is one.
	 * @return false if the claim was taken over
	 */
	public boolean setResource(Claim.Owned claim, UUID resourceId) {
		return this.jdbc.sql(RESOURCE)
			.param("resourceId", resourceId)
			.param("scope", claim.scope())
			.param("key", claim.key())
			.param("token", claim.token())
			.update() == 1;
	}

	/** The SHA-256 of the method and path and the request's canonical body, in hex. */
	public static String hash(String methodPath, String canonicalBody) {
		try {
			MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
			sha256.update(methodPath.getBytes(StandardCharsets.UTF_8));
			sha256.update((byte) '\n');
			sha256.update(canonicalBody.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(sha256.digest());
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("Every Java platform has SHA-256", ex);
		}
	}

	private record Row(String methodPath, String requestHash, String state, @Nullable Long claimedUntil,
			@Nullable Integer responseStatus, @Nullable String responseBody) {
	}

}
