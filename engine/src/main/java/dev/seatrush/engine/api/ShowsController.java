package dev.seatrush.engine.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import dev.seatrush.engine.payments.IdempotencyStore;
import dev.seatrush.engine.payments.IdempotencyStore.Claim;
import dev.seatrush.engine.payments.Payment;
import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.payments.PaymentRequest;
import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.payments.Settlement;
import dev.seatrush.engine.seats.ExtendOutcome;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.ReleaseOutcome;
import dev.seatrush.engine.show.EndedShow;
import dev.seatrush.engine.show.LiveShow;
import dev.seatrush.engine.show.ShowActionRefused;
import dev.seatrush.engine.show.ShowService;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The engine's part of API v1 (ARCHITECTURE.md Section 5): creating a show, its state, and the
 * visitor's actions. {@code /status}, {@code /wake} and {@code /engine/stats} are the Durable
 * Object's; the Worker answers every refusal of method, path, size and {@code Origin} before a request
 * gets here, and the engine trusts {@code X-Visitor} and {@code X-Engine-Api} because only the Durable
 * Object reaches its port (Section 11).
 *
 * <p>Show routes need the buyer token ({@link BuyerTokens}): an unknown show is
 * {@code 404 show_not_found} (after a restart too, whose new key no token passes); then a token that
 * is missing, wrong or another show's is {@code 401 unauthorized}. Every {@code POST} under
 * {@code /shows} needs an {@code Idempotency-Key}, which decides before the show's step: on an ended
 * show, a key's stored answer is replayed and a pay request's key resumes its payment, and any other
 * action answers {@code 410 show_ended} with its {@code endReason}; the ended show's state carries the
 * result.
 */
@RestController
@RequestMapping("/api/v1")
class ShowsController {

	/** How long a client waits before trying again when every show slot is taken. */
	static final int SERVER_FULL_RETRY_SECONDS = 10;

	private static final Logger logger = LoggerFactory.getLogger(ShowsController.class);

	private final ShowService shows;

	private final PaymentService payments;

	private final IdempotencyStore idempotency;

	private final ActionKeys keys;

	private final BuyerTokens tokens;

	private final StateWriter states;

	private final JsonMapper json;

	ShowsController(ShowService shows, PaymentService payments, IdempotencyStore idempotency, ActionKeys keys,
			BuyerTokens tokens, StateWriter states, JsonMapper json) {
		this.shows = shows;
		this.payments = payments;
		this.idempotency = idempotency;
		this.keys = keys;
		this.tokens = tokens;
		this.states = states;
		this.json = json;
	}

	/**
	 * {@code POST /shows} (6.1, D15): a new show for the visitor ({@code X-Visitor}), whose running show,
	 * if any, ends as {@code replaced}; {@code 503 server_full} when other shows take every slot. The key's
	 * scope is the visitor. The stored answer is kept without its buyer token, which is made again on a
	 * replay.
	 */
	@PostMapping("/shows")
	ResponseEntity<String> create(HttpServletRequest request) {
		String visitor = ApiRequests.visitor(request);
		String key = ApiRequests.idempotencyKey(request);
		ApiRequests.object(this.json, ApiRequests.body(request), Set.of());
		String methodPath = "POST /api/v1/shows";
		Claim claim = this.idempotency.claim("visitor:" + visitor, key, methodPath,
				IdempotencyStore.hash(methodPath, ApiRequests.canonical(this.json, Map.of())));
		return switch (claim) {
			case Claim.Replay replay -> withToken(replay.status(), replay.body(), true).response();
			case Claim.InProgress _ -> this.keys.answer(ApiProblem.requestInProgress()).response();
			case Claim.Reused _ -> this.keys.answer(ApiProblem.idempotencyKeyReused()).response();
			case Claim.Owned owned -> createOwned(owned, visitor).response();
		};
	}

	private ApiAnswer createOwned(Claim.Owned claim, String visitor) {
		LiveShow show;
		try {
			show = this.shows.createFor(visitor);
		}
		catch (ShowService.ServerFull full) {
			this.idempotency.retryable(claim);
			return this.keys.answer(ApiProblem.serverFull(full.running(), full.max(), SERVER_FULL_RETRY_SECONDS));
		}
		catch (RuntimeException ex) {
			String errorId = UUID.randomUUID().toString();
			logger.error("A show could not be created: error {}", errorId, ex);
			this.idempotency.retryable(claim);
			return this.keys.answer(ApiProblem.internalError(errorId));
		}
		UUID visitorId = show.visitorId();
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("showId", show.id().toString());
		body.put("buyerId", visitorId.toString());
		body.put("seed", show.seed());
		body.put("settingsVersion", show.settings().settingsVersion());
		body.put("state", this.states.live(show, visitorId, 0));
		String stored = this.json.writeValueAsString(body);
		this.idempotency.done(claim, 201, stored);
		return withToken(201, stored, false);
	}

	/** A stored {@code POST /shows} answer with its buyer token, made again from the buyer id. */
	private ApiAnswer withToken(int status, String stored, boolean replayed) {
		if (status != 201) {
			return new ApiAnswer(status, stored, replayed, null);
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> body = this.json.readValue(stored, LinkedHashMap.class);
		Map<String, Object> answer = new LinkedHashMap<>();
		for (Map.Entry<String, Object> field : body.entrySet()) {
			answer.put(field.getKey(), field.getValue());
			if (field.getKey().equals("buyerId")) {
				answer.put("buyerToken", this.tokens.token(UUID.fromString((String) field.getValue())));
			}
		}
		return new ApiAnswer(status, this.json.writeValueAsString(answer), replayed, null);
	}

	/** {@code GET /shows/{showId}/state?since={cursor}}: the poll (D14), which also tells the show the page is alive. */
	@GetMapping("/shows/{showId}/state")
	ResponseEntity<String> state(@PathVariable String showId, @RequestParam(name = "since", required = false)
	@Nullable String since, HttpServletRequest request) {
		Caller caller = caller(showId, request);
		long cursor = cursor(since);
		Map<String, Object> state;
		if (caller.live() != null) {
			caller.live().polled(caller.buyerId());
			state = this.states.live(caller.live(), caller.buyerId(), cursor);
		}
		else {
			EndedShow ended = caller.ended();
			if (ended.result() == null) {
				// Its check failed: there is no result to show, so the page stops polling here.
				throw ApiProblem.showEnded(ended.endReason());
			}
			state = this.states.ended(ended, caller.buyerId(), cursor);
		}
		return new ApiAnswer(200, this.json.writeValueAsString(state)).response();
	}

	/** {@code POST /shows/{showId}/skip}: {@code 200 { speed: 8 }}. */
	@PostMapping("/shows/{showId}/skip")
	ResponseEntity<String> skip(@PathVariable String showId, HttpServletRequest request) {
		return action(showId, request, "skip", Set.of(), (call) -> {
			int speed = refused(call.show(), () -> call.show().skip());
			return ok(200, Map.of("speed", speed));
		});
	}

	/** {@code POST /shows/{showId}/turn/extend}: {@code 200 { turnEndsAtMs, extensionsLeft }}. */
	@PostMapping("/shows/{showId}/turn/extend")
	ResponseEntity<String> extendTurn(@PathVariable String showId, HttpServletRequest request) {
		return action(showId, request, "turn/extend", Set.of(), (call) -> {
			long endsAt = refused(call.show(), () -> call.show().extendTurnAs(call.buyerId()));
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("turnEndsAtMs", endsAt);
			body.put("extensionsLeft", call.show().view(call.buyerId()).turnExtensionsLeft());
			return ok(200, body);
		});
	}

	/**
	 * {@code POST /shows/{showId}/holds} {@code { seatId, fallback? }}: {@code 201 { holdId, seatId,
	 * heldUntilMs, extensionsLeft, fellBack }}. {@code fallback: "next_best"} is the suggested seat's
	 * button (6.3).
	 */
	@PostMapping("/shows/{showId}/holds")
	ResponseEntity<String> hold(@PathVariable String showId, HttpServletRequest request) {
		return action(showId, request, "holds", Set.of("seatId", "fallback"), (call) -> {
			int seatId = ApiRequests.integer(call.body(), "seatId");
			String fallback = ApiRequests.optionalText(call.body(), "fallback");
			if (fallback != null && !fallback.equals("next_best")) {
				throw ApiProblem.invalidRequest("fallback is \"next_best\" or nothing.");
			}
			if (!call.show().seats().hall().contains(seatId)) {
				throw ApiProblem.invalidRequest("There is no seat " + seatId + ".");
			}
			HoldOutcome outcome = refused(call.show(),
					() -> call.show().holdAs(call.buyerId(), seatId, fallback != null));
			return switch (outcome) {
				case HoldOutcome.Held held -> {
					// The view's, if it still has this hold: a hold made while the visitor is away is pushed on.
					var view = call.show().view(call.buyerId());
					Map<String, Object> body = new LinkedHashMap<>();
					body.put("holdId", held.holdId().toString());
					body.put("seatId", held.seatId());
					body.put("heldUntilMs", held.holdId().equals(view.holdId()) && view.heldUntilMs() != null
							? view.heldUntilMs() : held.heldUntilMs());
					body.put("extensionsLeft", held.extensionsLeft());
					body.put("fellBack", held.fellBack());
					yield ok(201, body);
				}
				case HoldOutcome.AlreadyHolding _ -> throw ApiProblem.alreadyHolding();
				case HoldOutcome.SeatTaken taken -> throw ApiProblem.seatTaken(taken.nextBest());
				case HoldOutcome.SoldOut _ -> throw ApiProblem.soldOut();
			};
		});
	}

	/** {@code POST /shows/{showId}/holds/{holdId}/extend}: {@code 200 { heldUntilMs, extensionsLeft }}. */
	@PostMapping("/shows/{showId}/holds/{holdId}/extend")
	ResponseEntity<String> extendHold(@PathVariable String showId, @PathVariable String holdId,
			HttpServletRequest request) {
		UUID hold = holdId(holdId);
		return action(showId, request, "holds/" + hold + "/extend", Set.of(), (call) -> {
			ExtendOutcome outcome = refused(call.show(), () -> call.show().extendHoldAs(call.buyerId(), hold));
			return switch (outcome) {
				case ExtendOutcome.Extended extended -> {
					Map<String, Object> body = new LinkedHashMap<>();
					body.put("heldUntilMs", extended.heldUntilMs());
					body.put("extensionsLeft", extended.extensionsLeft());
					yield ok(200, body);
				}
				case ExtendOutcome.NoExtensionsLeft _ -> throw ApiProblem.noExtensionsLeft();
				case ExtendOutcome.HoldExpired _ -> throw ApiProblem.holdExpired();
			};
		});
	}

	/** {@code POST /shows/{showId}/holds/{holdId}/release}: {@code 200 { seatId }}. */
	@PostMapping("/shows/{showId}/holds/{holdId}/release")
	ResponseEntity<String> release(@PathVariable String showId, @PathVariable String holdId,
			HttpServletRequest request) {
		UUID hold = holdId(holdId);
		return action(showId, request, "holds/" + hold + "/release", Set.of(), (call) -> {
			ReleaseOutcome outcome = refused(call.show(), () -> call.show().releaseAs(call.buyerId(), hold));
			return switch (outcome) {
				case ReleaseOutcome.Released released -> ok(200, Map.of("seatId", released.seatId()));
				case ReleaseOutcome.HoldExpired _ -> throw ApiProblem.holdExpired();
				case ReleaseOutcome.PaymentInProgress _ -> throw ApiProblem.paymentInProgress();
			};
		});
	}

	/**
	 * {@code POST /shows/{showId}/payments} {@code { holdId, amountCoins }}: {@code 201} captured with the
	 * ticket, or {@code 202} unknown (6.4). The pay request claims its key itself and resumes its work on
	 * a retry, so this route does not claim it again. Once the show is over (ending, or ended), the key
	 * still decides first ({@link PaymentService#payAfterEnd}, from M5's review): a stored answer is
	 * replayed, and "Try again" with the key of a {@code 202} returns the ticket the callback or the
	 * reconciler settled; a key that made no payment answers {@code 410 show_ended}.
	 */
	@PostMapping("/shows/{showId}/payments")
	ResponseEntity<String> pay(@PathVariable String showId, HttpServletRequest request) {
		Caller caller = caller(showId, request);
		String key = ApiRequests.idempotencyKey(request);
		ObjectNode body = ApiRequests.object(this.json, ApiRequests.body(request), Set.of("holdId", "amountCoins"));
		PaymentRequest payment = new PaymentRequest(ApiRequests.uuid(body, "holdId"),
				ApiRequests.integer(body, "amountCoins"));
		PaymentAnswer answer = pay(caller, key, payment);
		return new ApiAnswer(answer.status(), answer.body(), answer.replayed(), null).response();
	}

	private PaymentAnswer pay(Caller caller, String key, PaymentRequest payment) {
		LiveShow live = caller.live();
		if (live != null) {
			try {
				return live.payAs(caller.buyerId(), key, payment.holdId(), payment.amountCoins());
			}
			catch (ShowActionRefused refused) {
				if (!"show_ended".equals(refused.code())) {
					throw problem(live, refused);
				}
				// The show is over: as for an ended show, below.
			}
		}
		Hall hall = (live != null) ? live.seats().hall() : caller.ended().hall();
		String endReason = (live != null) ? live.endReason() : caller.ended().endReason();
		return this.payments.payAfterEnd(caller.showId(), hall, caller.buyerId(), key, payment, endReason);
	}

	/** {@code GET /shows/{showId}/payments/{paymentId}}: the payment's status, and its ticket once captured. */
	@GetMapping("/shows/{showId}/payments/{paymentId}")
	ResponseEntity<String> payment(@PathVariable String showId, @PathVariable String paymentId,
			HttpServletRequest request) {
		Caller caller = caller(showId, request);
		UUID id = ApiRequests.parseUuid(paymentId);
		Optional<Payment> found = (id != null) ? this.payments.find(id) : Optional.empty();
		Payment payment = found
			.filter((p) -> p.showId().equals(caller.showId()) && p.buyerId().equals(caller.buyerId()))
			.orElseThrow(() -> ApiProblem.invalidRequest("You have no such payment in this show."));
		boolean staged = (caller.live() != null) ? caller.live().paymentStaged(caller.buyerId(), payment.id())
				: caller.ended().paymentStaged(caller.buyerId(), payment.id());
		Hall hall = (caller.live() != null) ? caller.live().seats().hall() : caller.ended().hall();
		Map<String, Object> body = StateWriter.payment(payment, staged);
		Map<String, Object> ticket = null;
		if (this.payments.outcome(payment) instanceof Settlement.Captured captured) {
			ticket = StateWriter.ticket(hall, captured.ticket().id(), captured.ticket().seatId(),
					payment.settledAtWallMs());
		}
		body.put("ticket", ticket);
		return new ApiAnswer(200, this.json.writeValueAsString(body)).response();
	}

	/**
	 * {@code POST /shows/{showId}/away}: the page is hidden; the visitor's turn and hold pause (D19, 6.1).
	 * {@code 200 { pauseLeftWallMs }}.
	 */
	@PostMapping("/shows/{showId}/away")
	ResponseEntity<String> away(@PathVariable String showId, HttpServletRequest request) {
		return action(showId, request, "away", Set.of(), (call) -> {
			long left = refused(call.show(), () -> call.show().away(call.buyerId()));
			return ok(200, Map.of("pauseLeftWallMs", left));
		});
	}

	/** {@code POST /shows/{showId}/leave}: the show ends early ({@code visitor_left}). */
	@PostMapping("/shows/{showId}/leave")
	ResponseEntity<String> leave(@PathVariable String showId, HttpServletRequest request) {
		return action(showId, request, "leave", Set.of(), (call) -> {
			boolean left = refused(call.show(), () -> call.show().leave(call.buyerId()));
			if (!left) {
				throw ApiProblem.showEnded(call.show().endReason());
			}
			return ok(200, Map.of("endReason", LiveShow.VISITOR_LEFT));
		});
	}

	/** Any other path under {@code /api/v1}: {@code 404}, as problem details. */
	@RequestMapping("/**")
	ResponseEntity<String> notFound() {
		return new ApiAnswer(404, ApiExceptionHandler.NOT_FOUND_BODY).response();
	}

	// The steps every show route shares.

	/** Who asks, about which show: the show, then the token, then the buyer's place in that show. */
	private record Caller(UUID showId, UUID buyerId, @Nullable LiveShow live, @Nullable EndedShow ended) {
	}

	private Caller caller(String showIdText, HttpServletRequest request) {
		UUID showId = ApiRequests.parseUuid(showIdText);
		if (showId == null) {
			throw ApiProblem.showNotFound();
		}
		LiveShow live = this.shows.find(showId).orElse(null);
		EndedShow ended = (live == null) ? this.shows.findEnded(showId).orElse(null) : null;
		if (live == null && ended == null) {
			throw ApiProblem.showNotFound();
		}
		UUID buyerId = this.tokens.verify(ApiRequests.bearer(request)).orElseThrow(ApiProblem::unauthorized);
		boolean member = (live != null) ? live.hasHttpBuyer(buyerId) : ended.hasHttpBuyer(buyerId);
		if (!member) {
			throw ApiProblem.unauthorized();
		}
		return new Caller(showId, buyerId, live, ended);
	}

	/** A running show; an ended one answers {@code 410 show_ended}. */
	private static LiveShow liveOrEnded(Caller caller) {
		if (caller.live() == null) {
			throw ApiProblem.showEnded(caller.ended().endReason());
		}
		return caller.live();
	}

	/** An action's request, once read and checked. */
	private record Call(LiveShow show, UUID buyerId, ObjectNode body) {
	}

	/**
	 * A show action under its idempotency key ({@link ActionKeys}): the caller and the show, the key,
	 * the body with only the {@code fields} the route takes, and then the work. The key comes before the
	 * show's step (D12): once the show has ended, a key with a stored answer still replays it, and a new
	 * key is answered {@code 410 show_ended}, which it keeps, as on a show that is ending. (Changed after
	 * M5's review: an ended show answered {@code 410} before the key was looked at.)
	 */
	private ResponseEntity<String> action(String showIdText, HttpServletRequest request, String route,
			Set<String> fields, Function<Call, ApiAnswer> work) {
		Caller caller = caller(showIdText, request);
		String key = ApiRequests.idempotencyKey(request);
		ObjectNode body = ApiRequests.object(this.json, ApiRequests.body(request), fields);
		Map<String, Object> canonical = new LinkedHashMap<>();
		body.propertyNames().forEach((name) -> canonical.put(name, this.json.convertValue(body.get(name), Object.class)));
		String methodPath = "POST /api/v1/shows/" + caller.showId() + "/" + route;
		return this.keys
			.run(caller.buyerId().toString(), key, methodPath, ApiRequests.canonical(this.json, canonical),
					() -> work.apply(new Call(liveOrEnded(caller), caller.buyerId(), body)))
			.response();
	}

	private ApiAnswer ok(int status, Map<String, Object> body) {
		return new ApiAnswer(status, this.json.writeValueAsString(body));
	}

	/** Runs a show's action, its refusals as Section 5's codes. */
	private static <T> T refused(LiveShow show, java.util.function.Supplier<T> action) {
		try {
			return action.get();
		}
		catch (ShowActionRefused refused) {
			throw problem(show, refused);
		}
	}

	/** A show's refusal as Section 5's code. */
	private static RuntimeException problem(LiveShow show, ShowActionRefused refused) {
		return switch (refused.code()) {
			case "not_in_queue" -> ApiProblem.notInQueue(refused.getMessage());
			case "not_your_turn" -> ApiProblem.notYourTurn(refused.getMessage());
			case "no_extensions_left" -> ApiProblem.noExtensionsLeft();
			case "sold_out" -> ApiProblem.soldOut();
			case "show_ended" -> ApiProblem.showEnded(show.endReason());
			default -> new IllegalStateException("A refusal without an API code: " + refused.code(), refused);
		};
	}

	private static long cursor(@Nullable String since) {
		if (since == null || since.isEmpty()) {
			return 0;
		}
		try {
			long cursor = Long.parseLong(since);
			if (cursor >= 0) {
				return cursor;
			}
		}
		catch (NumberFormatException ex) {
			// Below.
		}
		throw ApiProblem.invalidRequest("since must be a cursor from an earlier answer.");
	}

	private static UUID holdId(String text) {
		UUID hold = ApiRequests.parseUuid(text);
		if (hold == null) {
			throw ApiProblem.invalidRequest("That is not a hold id.");
		}
		return hold;
	}

}
