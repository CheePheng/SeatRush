package dev.seatrush.engine.api;

import java.util.UUID;
import java.util.function.Supplier;

import dev.seatrush.engine.payments.IdempotencyStore;
import dev.seatrush.engine.payments.IdempotencyStore.Claim;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.stereotype.Component;

/**
 * Idempotency keys for the show actions other than a payment (D12, ARCHITECTURE.md Section 5): skip,
 * the turn's and the hold's extensions, a hold, a release, away and leave. The payment's own key is
 * claimed inside {@code PaymentService.pay}, which resumes its work on a retry. One store and one
 * rule for both: the request claims its key; the same key and request, done, replays the stored
 * answer ({@code Idempotency-Replayed: true}); the same key with a different request is
 * {@code 422 idempotency_key_reused}; a key still claimed is {@code 409 request_in_progress}; final
 * answers ({@code 2xx} and the engine's own {@code 4xx}) are stored, any {@code 5xx} leaves the key
 * free for a retry.
 */
@Component
class ActionKeys {

	private static final Logger logger = LoggerFactory.getLogger(ActionKeys.class);

	private final IdempotencyStore idempotency;

	private final JsonMapper json;

	ActionKeys(IdempotencyStore idempotency, JsonMapper json) {
		this.idempotency = idempotency;
		this.json = json;
	}

	/**
	 * Runs an action under its key.
	 * @param scope the buyer, for show actions
	 * @param methodPath such as {@code POST /api/v1/shows/{id}/skip}
	 * @param canonicalBody the request's fields, sorted, as JSON ({@link ApiRequests#canonical})
	 * @param action the work; an {@link ApiProblem} it throws is its answer
	 */
	ApiAnswer run(String scope, String key, String methodPath, String canonicalBody, Supplier<ApiAnswer> action) {
		Claim claim = this.idempotency.claim(scope, key, methodPath, IdempotencyStore.hash(methodPath, canonicalBody));
		return switch (claim) {
			case Claim.Replay replay -> new ApiAnswer(replay.status(), replay.body(), true, null);
			case Claim.InProgress _ -> answer(ApiProblem.requestInProgress());
			case Claim.Reused _ -> answer(ApiProblem.idempotencyKeyReused());
			case Claim.Owned owned -> owned(owned, action);
		};
	}

	private ApiAnswer owned(Claim.Owned claim, Supplier<ApiAnswer> action) {
		ApiAnswer answer;
		try {
			answer = action.get();
		}
		catch (ApiProblem problem) {
			answer = answer(problem);
		}
		catch (RuntimeException ex) {
			String errorId = UUID.randomUUID().toString();
			logger.error("An API action failed: error {}", errorId, ex);
			answer = answer(ApiProblem.internalError(errorId));
		}
		try {
			if (answer.isFinal()) {
				this.idempotency.done(claim, answer.status(), answer.body());
			}
			else {
				this.idempotency.retryable(claim);
			}
		}
		catch (RuntimeException ex) {
			// The claim then runs out on its own, and a retry takes it over.
			logger.warn("An API action's answer could not be stored with its key", ex);
		}
		return answer;
	}

	ApiAnswer answer(ApiProblem problem) {
		return new ApiAnswer(problem.status(), this.json.writeValueAsString(problem.body()), false,
				problem.retryAfterSeconds());
	}

}
