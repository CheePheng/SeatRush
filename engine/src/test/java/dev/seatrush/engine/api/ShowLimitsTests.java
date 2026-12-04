package dev.seatrush.engine.api;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.show.LiveShow;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;

import static dev.seatrush.engine.api.ApiClient.assertCode;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The show limits over HTTP (ARCHITECTURE.md 6.1, D15, D19, D21; TASKS.md M5): a third show at once is
 * {@code 503 server_full}; a second show from the same visitor ends the first ({@code replaced}); a show
 * left without polls ends as {@code quiet} 60 s after its last poll; a show sent {@code away} survives 2
 * minutes without polls, its hold's remaining time unchanged; and the engine report on the management
 * port follows shows as they start and end. The shipped limits (2 shows, 60 s, 3 minutes of pause) on
 * the API tests' clock, moved by hand.
 */
@ApiTest
class ShowLimitsTests {

	@Value("${local.server.port}")
	private int apiPort;

	@Value("${local.management.port}")
	private int managementPort;

	@Autowired
	private JsonMapper json;

	@Autowired
	private ManualWallClock wall;

	@Autowired
	private ShowService shows;

	@Autowired
	private JdbcClient jdbc;

	private ApiClient api;

	@BeforeEach
	void noShowLeftOver() throws InterruptedException {
		this.api = new ApiClient(this.apiPort, this.json);
		// Shows other test classes of this context left running would take slots.
		for (LiveShow show : this.shows.running()) {
			show.endEarly(LiveShow.REPLACED);
		}
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (!this.shows.running().stream().allMatch((show) -> !show.saleOn())) {
			assertThat(System.nanoTime()).isLessThan(deadline);
			Thread.sleep(20);
		}
	}

	@Test
	void aThirdShowIsRefusedAndASecondShowFromTheSameVisitorEndsTheFirst() throws Exception {
		ApiClient.Show first = this.api.create("limits-visitor-a");
		ApiClient.Show other = this.api.create("limits-visitor-b");
		String key = UUID.randomUUID().toString();
		ApiClient.Answer full = this.api.createAnswer("limits-visitor-c", key);
		System.out.println("limits: a third visitor's show: " + full.status() + " " + full.body() + " Retry-After "
				+ full.header("Retry-After"));
		assertCode(full, 503, "server_full");
		assertThat(full.json().path("running").asInt()).isEqualTo(2);
		assertThat(full.json().path("max").asInt()).isEqualTo(2);
		assertThat(full.json().path("retryAfterSeconds").asInt()).isEqualTo(10);
		assertThat(full.header("Retry-After")).isEqualTo("10");
		// A 5xx leaves the key free: the same request, retried, is refused again rather than replayed.
		assertCode(this.api.createAnswer("limits-visitor-c", key), 503, "server_full");

		// The first visitor again: their running show ends, and this one takes its slot.
		ApiClient.Show second = this.api.create("limits-visitor-a");
		assertThat(second.showId()).isNotEqualTo(first.showId());
		JsonNode replaced = this.api.awaitState(first, (state) -> !state.path("result").isNull());
		System.out.println("limits: the first show's result " + replaced.path("result"));
		assertThat(replaced.path("phase").asString()).isEqualTo("ended");
		assertThat(replaced.path("result").path("endReason").asString()).isEqualTo("replaced");
		assertCode(this.api.post(first, "skip", null), 410, "show_ended");
		assertThat(this.api.state(second, 0).json().path("phase").asString()).isEqualTo("doors");

		assertThat(this.api.post(second, "leave", null).status()).isEqualTo(200);
		assertThat(this.api.post(other, "leave", null).status()).isEqualTo(200);
	}

	@Test
	void aShowLeftWithoutPollsEndsAsQuiet() throws Exception {
		ApiClient.Show show = this.api.create("limits-visitor-quiet");
		this.wall.advanceMs(3_000);
		this.api.awaitState(show, (state) -> state.path("phase").asString().equals("turn"));
		// The last poll, at 3 s; 59.9 s later the show still runs.
		this.wall.advanceMs(59_900);
		Thread.sleep(300);
		LiveShow running = this.shows.find(UUID.fromString(show.showId())).orElseThrow();
		assertThat(running.saleOn()).isTrue();
		this.wall.advanceMs(200);
		// The end is awaited without polling: a poll tells the show the page is alive, and one handled
		// before the show's next look at the clock would start the 60 s again on a clock that does not
		// move again (changed after M5's review). Once the show has ended, a poll reads its result.
		running.result().get(60, TimeUnit.SECONDS);
		JsonNode quiet = awaitEnded(show);
		System.out.println("limits: a show left without polls: " + quiet.path("result"));
		assertThat(quiet.path("result").path("endReason").asString()).isEqualTo("quiet");
		assertThat(this.jdbc.sql("SELECT end_reason FROM shows WHERE id = :id")
			.param("id", UUID.fromString(show.showId()))
			.query(String.class)
			.single()).isEqualTo("quiet");
	}

	@Test
	void aShowSentAwaySurvivesTwoMinutesWithoutPollsWithItsHoldsRemainingTimeUnchanged() throws Exception {
		ApiClient.Show show = this.api.create("limits-visitor-away");
		this.wall.advanceMs(3_000);
		this.api.awaitState(show, (state) -> state.path("phase").asString().equals("turn"));
		ApiClient.Answer hold = this.api.post(show, "holds", "{\"seatId\":2}");
		assertThat(hold.status()).isEqualTo(201);
		JsonNode before = this.api.state(show, 0).json();
		long remainingBefore = before.path("you").path("hold").path("heldUntilMs").asLong()
				- before.path("showTimeMs").asLong();

		ApiClient.Answer away = this.api.post(show, "away", null);
		assertThat(away.status()).as(away.body()).isEqualTo(200);
		assertThat(away.json().path("pauseLeftWallMs").asLong()).isEqualTo(180_000);
		// While away the hold's end is pushed ahead by the pause left, so nothing takes the seat.
		long pushedUntil = heldUntil(show);
		assertThat(pushedUntil).isEqualTo(before.path("you").path("hold").path("heldUntilMs").asLong() + 180_000);

		// Two minutes, no poll: past the quiet rule's 60 s, and past the hold's own two minutes.
		for (int step = 0; step < 4; step++) {
			this.wall.advanceMs(30_000);
			Thread.sleep(100);
		}
		LiveShow running = this.shows.find(UUID.fromString(show.showId())).orElseThrow();
		assertThat(running.saleOn()).as("the show survives").isTrue();
		assertThat(seatStatus(show, 2)).isEqualTo("HELD");

		// The first poll: back, the pause counted, the hold as it was.
		JsonNode after = this.api.state(show, 0).json();
		long remainingAfter = after.path("you").path("hold").path("heldUntilMs").asLong()
				- after.path("showTimeMs").asLong();
		System.out.println("limits: away for 120,000 ms without polls: the hold had " + remainingBefore
				+ " ms left before, " + remainingAfter + " ms after (show time " + before.path("showTimeMs").asLong()
				+ " then " + after.path("showTimeMs").asLong() + "); paused " + after.path("you").path("paused"));
		assertThat(after.path("phase").asString()).isEqualTo("held");
		assertThat(after.path("you").path("paused").asBoolean()).isFalse();
		assertThat(remainingAfter).isEqualTo(remainingBefore);
		assertThat(heldUntil(show)).isEqualTo(after.path("you").path("hold").path("heldUntilMs").asLong());
		// The pause used counts: 60 s of the 3 minutes are left.
		assertThat(this.api.post(show, "away", null).json().path("pauseLeftWallMs").asLong()).isEqualTo(60_000);
		this.api.state(show, 0);
		assertThat(this.api.post(show, "leave", null).status()).isEqualTo(200);
	}

	@Test
	void theEngineReportFollowsShowsAsTheyStartAndEnd() throws Exception {
		awaitNoShowRunning();
		JsonNode idle = report();
		System.out.println("limits: the engine report with no show running: " + idle);
		assertThat(idle.path("apiVersion").asInt()).isEqualTo(1);
		assertThat(idle.path("runningShows").asInt()).isZero();
		assertThat(idle.path("shows").size()).isZero();

		ApiClient.Show show = this.api.create("limits-visitor-report");
		JsonNode running = report();
		System.out.println("limits: the engine report with a show running: " + running);
		assertThat(running.path("runningShows").asInt()).isEqualTo(1);
		assertThat(running.path("idleForMs").asLong()).isZero();
		assertThat(running.path("showRanSinceStart").asBoolean()).isTrue();
		assertThat(running.path("shows").get(0).path("showId").asString()).isEqualTo(show.showId());
		assertThat(running.path("shows").get(0).path("visitor").asString()).isEqualTo("limits-visitor-report");
		this.wall.advanceMs(1_500);
		assertThat(report().path("shows").get(0).path("runningForMs").asLong()).isGreaterThanOrEqualTo(1_500);

		assertThat(this.api.post(show, "leave", null).status()).isEqualTo(200);
		awaitEnded(show);
		awaitNoShowRunning();
		JsonNode ended = report();
		this.wall.advanceMs(5_000);
		JsonNode later = report();
		System.out.println("limits: the engine report after the show ended: " + ended + "; 5,000 ms later: " + later);
		assertThat(ended.path("runningShows").asInt()).isZero();
		assertThat(later.path("idleForMs").asLong()).isEqualTo(ended.path("idleForMs").asLong() + 5_000);
		assertThat(later.path("stats").path("showsEnded").asLong()).isPositive();

		// Since M6's review the report lists the shows that ended in the last 10 minutes, with how long each ran
		// and how long ago it ended, so the Durable Object ends the visitor's show time when the show ended.
		JsonNode end = endedEntry(ended, show.showId());
		assertThat(end).as("the ended show in " + ended).isNotNull();
		assertThat(end.path("visitor").asString()).isEqualTo("limits-visitor-report");
		assertThat(end.path("ranForMs").asLong()).isGreaterThanOrEqualTo(1_500);
		assertThat(end.path("endedForMs").asLong()).isEqualTo(ended.path("idleForMs").asLong());
		JsonNode endLater = endedEntry(later, show.showId());
		assertThat(endLater).isNotNull();
		assertThat(endLater.path("ranForMs").asLong()).isEqualTo(end.path("ranForMs").asLong());
		assertThat(endLater.path("endedForMs").asLong()).isEqualTo(end.path("endedForMs").asLong() + 5_000);
		// Listed for 10 minutes after the end (600,000 ms; ShowService.ENDED_SHOWS_LISTED_FOR), then no more.
		this.wall.advanceMs(600_000 - endLater.path("endedForMs").asLong() - 1);
		JsonNode last = report();
		assertThat(endedEntry(last, show.showId())).as(last.toString()).isNotNull();
		assertThat(endedEntry(last, show.showId()).path("endedForMs").asLong()).isEqualTo(599_999);
		this.wall.advanceMs(1);
		JsonNode gone = report();
		System.out.println("limits: the ended show in the report " + end + "; 5,000 ms later " + endLater
				+ "; listed until 599,999 ms after its end: " + endedEntry(last, show.showId()) + "; at 600,000 ms: "
				+ gone.path("endedShows"));
		assertThat(endedEntry(gone, show.showId())).as(gone.toString()).isNull();
	}

	private static JsonNode endedEntry(JsonNode report, String showId) {
		assertThat(report.path("endedShows").isArray()).as(report.toString()).isTrue();
		for (JsonNode entry : report.path("endedShows")) {
			if (showId.equals(entry.path("showId").asString())) {
				return entry;
			}
		}
		return null;
	}

	private JsonNode report() {
		ApiClient.Answer answer = new ApiClient(this.managementPort, this.json).get("/actuator/engine", null);
		assertThat(answer.status()).as(answer.body()).isEqualTo(200);
		return answer.json();
	}

	private void awaitNoShowRunning() throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
		while (!this.shows.running().isEmpty()) {
			assertThat(System.nanoTime()).as("shows still running: " + this.shows.running()).isLessThan(deadline);
			Thread.sleep(50);
		}
	}

	private JsonNode awaitEnded(ApiClient.Show show) throws InterruptedException {
		return this.api.awaitState(show, (state) -> !state.path("result").isNull());
	}

	private long heldUntil(ApiClient.Show show) {
		Long until = this.jdbc.sql("""
				SELECT held_until_ms FROM seats WHERE show_id = :showId AND held_by = :buyerId AND status = 'HELD'""")
			.param("showId", UUID.fromString(show.showId()))
			.param("buyerId", UUID.fromString(show.buyerId()))
			.query(Long.class)
			.single();
		return (until != null) ? until : -1;
	}

	private String seatStatus(ApiClient.Show show, int seatId) {
		return this.jdbc.sql("SELECT status FROM seats WHERE show_id = :showId AND seat_id = :seatId")
			.param("showId", UUID.fromString(show.showId()))
			.param("seatId", seatId)
			.query(String.class)
			.single();
	}

}
