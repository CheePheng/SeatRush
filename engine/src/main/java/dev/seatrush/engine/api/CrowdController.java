package dev.seatrush.engine.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import dev.seatrush.engine.show.LiveShow;
import dev.seatrush.engine.show.ShowActionRefused;
import dev.seatrush.engine.show.ShowService;
import dev.seatrush.engine.show.ShowSettings;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The load test's crowd routes (ARCHITECTURE.md Sections 5 and 12), with the {@code loadtest} profile
 * only: the deployed engine starts without it, so these paths answer {@code 404} there, and the Worker
 * never routes {@code /test}. Fixed in M5 so the API contract covers M13.
 *
 * <p>{@code POST /api/v1/test/crowds} {@code { seats? }} creates a crowd show: {@code seats} seats
 * (432 if not given; whole rows of 24), no bots, the usual queue, gate and timers; it takes a show slot.
 * {@code POST /api/v1/test/crowds/{showId}/buyers} adds an HTTP buyer and answers with their token and
 * state; the buyer then plays through the ordinary show routes. Crowd buyers poll every 5 s while they
 * wait ({@code nextPollMs}), every second once admitted; 1 in 10 have their first payment staged to time
 * out. Neither route needs an idempotency key: they are not under {@code /shows}.
 */
@RestController
@Profile("loadtest")
@RequestMapping("/api/v1/test/crowds")
class CrowdController {

	private final ShowService shows;

	private final BuyerTokens tokens;

	private final StateWriter states;

	private final ActionKeys keys;

	private final JsonMapper json;

	private final ShowSettings settings;

	CrowdController(ShowService shows, BuyerTokens tokens, StateWriter states, ActionKeys keys, JsonMapper json,
			ShowSettings settings) {
		this.shows = shows;
		this.tokens = tokens;
		this.states = states;
		this.keys = keys;
		this.json = json;
		this.settings = settings;
	}

	@PostMapping
	ResponseEntity<String> create(HttpServletRequest request) {
		ObjectNode body = ApiRequests.object(this.json, ApiRequests.body(request), Set.of("seats"));
		int seats = (body.get("seats") != null) ? ApiRequests.integer(body, "seats") : this.settings.hall().seats();
		LiveShow show;
		try {
			show = this.shows.createCrowd(seats);
		}
		catch (IllegalArgumentException ex) {
			throw ApiProblem.invalidRequest(ex.getMessage());
		}
		catch (ShowService.ServerFull full) {
			return this.keys
				.answer(ApiProblem.serverFull(full.running(), full.max(), ShowsController.SERVER_FULL_RETRY_SECONDS))
				.response();
		}
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("showId", show.id().toString());
		answer.put("seed", show.seed());
		answer.put("settingsVersion", show.settings().settingsVersion());
		answer.put("seats", show.seats().hall().seatCount());
		return new ApiAnswer(201, this.json.writeValueAsString(answer)).response();
	}

	@PostMapping("/{showId}/buyers")
	ResponseEntity<String> join(@PathVariable String showId, HttpServletRequest request) {
		ApiRequests.object(this.json, ApiRequests.body(request), Set.of());
		UUID id = ApiRequests.parseUuid(showId);
		LiveShow show = (id != null) ? this.shows.find(id).filter(LiveShow::crowd).orElse(null) : null;
		if (show == null) {
			if (id != null && this.shows.findEnded(id).isPresent()) {
				throw ApiProblem.showEnded(this.shows.findEnded(id).get().endReason());
			}
			throw ApiProblem.showNotFound();
		}
		UUID buyerId;
		try {
			buyerId = show.joinCrowd();
		}
		catch (ShowActionRefused refused) {
			throw refused.code().equals("sold_out") ? ApiProblem.soldOut() : ApiProblem.showEnded(show.endReason());
		}
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("showId", show.id().toString());
		answer.put("buyerId", buyerId.toString());
		answer.put("buyerToken", this.tokens.token(buyerId));
		answer.put("state", this.states.live(show, buyerId, 0));
		return new ApiAnswer(201, this.json.writeValueAsString(answer)).response();
	}

}
