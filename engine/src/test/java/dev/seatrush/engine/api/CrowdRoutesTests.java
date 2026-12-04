package dev.seatrush.engine.api;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.seatrush.engine.show.LiveShow;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The load test's crowd routes with the {@code loadtest} profile (ARCHITECTURE.md Sections 5 and 12):
 * a crowd show of whole rows, buyers who join one by one and then play through the ordinary show
 * routes, polling every 5 s while they wait and every second once admitted. {@link ApiContractTests}
 * checks that the same routes answer {@code 404} without the profile.
 */
@ApiTest
@ActiveProfiles("loadtest")
class CrowdRoutesTests {

	@Value("${local.server.port}")
	private int apiPort;

	@Autowired
	private JsonMapper json;

	@Autowired
	private ManualWallClock wall;

	@Autowired
	private ShowService shows;

	@Test
	void aCrowdShowsBuyersJoinWaitAndBuy() throws Exception {
		ApiClient api = new ApiClient(this.apiPort, this.json);
		ApiClient.Answer bad = api.post("/api/v1/test/crowds", null, null, "{\"seats\":6}");
		assertThat(bad.status()).as(bad.body()).isEqualTo(400);
		assertThat(bad.code()).isEqualTo("invalid_request");

		ApiClient.Answer created = api.post("/api/v1/test/crowds", null, null, "{\"seats\":8}");
		System.out.println("crowd: created " + created.status() + " " + created.body());
		assertThat(created.status()).as(created.body()).isEqualTo(201);
		String showId = created.json().path("showId").asString();
		assertThat(created.json().path("seats").asInt()).isEqualTo(8);
		LiveShow show = this.shows.find(UUID.fromString(showId)).orElseThrow();
		assertThat(show.crowd()).isTrue();

		List<ApiClient.Show> buyers = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			ApiClient.Answer joined = api.post("/api/v1/test/crowds/" + showId + "/buyers", null, null, null);
			assertThat(joined.status()).as(joined.body()).isEqualTo(201);
			JsonNode state = joined.json().path("state");
			assertThat(state.path("phase").asString()).isEqualTo("doors");
			assertThat(state.path("nextPollMs").asInt()).isEqualTo(5_000);
			buyers.add(new ApiClient.Show(showId, joined.json().path("buyerId").asString(),
					joined.json().path("buyerToken").asString(), joined));
		}
		this.wall.advanceMs(3_000);
		// One admission a twelfth of a second; the other two wait in the queue meanwhile.
		JsonNode first = null;
		for (ApiClient.Show buyer : buyers) {
			JsonNode state = api.state(buyer, 0).json();
			if (state.path("phase").asString().equals("queue")) {
				assertThat(state.path("nextPollMs").asInt()).isEqualTo(5_000);
			}
		}
		for (int i = 0; i < 4; i++) {
			this.wall.advanceMs(100);
			Thread.sleep(50);
		}
		for (ApiClient.Show buyer : buyers) {
			JsonNode turn = api.awaitState(buyer, (state) -> state.path("phase").asString().equals("turn"));
			assertThat(turn.path("nextPollMs").asInt()).isEqualTo(1_000);
			first = (first == null) ? turn : first;
		}
		// A buyer who joins after the doors joins the back of the queue.
		ApiClient.Answer late = api.post("/api/v1/test/crowds/" + showId + "/buyers", null, null, "{}");
		assertThat(late.status()).as(late.body()).isEqualTo(201);
		assertThat(late.json().path("state").path("you").path("place").asInt()).isEqualTo(4);

		ApiClient.Show buyer = buyers.getFirst();
		ApiClient.Answer hold = api.post(buyer, "holds", "{\"seatId\":2}");
		assertThat(hold.status()).as(hold.body()).isEqualTo(201);
		String holdId = hold.json().path("holdId").asString();
		String key = UUID.randomUUID().toString();
		String body = "{\"holdId\":\"" + holdId + "\",\"amountCoins\":48}";
		ApiClient.Answer paid = api.post(buyer, "payments", body, key);
		System.out.println("crowd: a buyer's first payment " + paid.status() + " " + paid.body());
		if (paid.status() == 202) {
			paid = api.post(buyer, "payments", body, key);
		}
		assertThat(paid.status()).as(paid.body()).isEqualTo(201);
		assertThat(paid.json().path("chargeCount").asInt()).isEqualTo(1);
		assertThat(api.state(buyer, 0).json().path("you").path("outcome").asString()).isEqualTo("ticket");
		// A crowd's buyer cannot end its show; nor can they skip.
		assertThat(api.post(buyer, "leave", null).code()).isEqualTo("not_your_turn");
		assertThat(api.post(buyers.get(1), "skip", null).code()).isEqualTo("not_in_queue");

		show.endEarly(LiveShow.REPLACED);
		JsonNode ended = api.awaitState(buyer, (state) -> !state.path("result").isNull());
		System.out.println("crowd: result " + ended.path("result"));
		assertThat(ended.path("result").path("sold").asInt()).isEqualTo(1);
		assertThat(ended.path("result").path("outOfOrderAdmissions").asLong()).isZero();
		assertThat(ended.path("result").path("yourWait").isNull()).isTrue();
	}

}
