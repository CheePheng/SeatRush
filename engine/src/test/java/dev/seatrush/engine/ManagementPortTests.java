package dev.seatrush.engine;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import dev.seatrush.engine.testdb.WithTestDatabase;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The management server has its own port and exposes only health (ARCHITECTURE.md D37), over
 * HTTP. Both ports are random here, so the tests never collide with a dev engine on 8080 and 8081.
 * The tests run on the shipped management settings: Spring Boot's test support moves the
 * management server to a random port of its own only because the shipped settings give it one
 * (8081). Without that setting, health would be served on the API port, and these tests would
 * fail. {@link ShippedSettingsTests} checks the port numbers themselves.
 */
@WithTestDatabase
// Pretend Bank's connector on any free port too (8090 as shipped), so this context never meets a
// dev engine or another test context on 8090.
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "seatrush.pretend-bank.port=0")
class ManagementPortTests {

	private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

	@Value("${local.server.port}")
	private int apiPort;

	@Value("${local.management.port}")
	private int managementPort;

	@Test
	void healthIsUpOnTheManagementPort() throws Exception {
		assertThat(this.managementPort).isNotEqualTo(this.apiPort);
		HttpResponse<String> health = get(this.managementPort, "/actuator/health");
		assertThat(health.statusCode()).isEqualTo(200);
		// Boot 4.2 also lists the probe groups (liveness, readiness); no component details.
		assertThat(health.body()).contains("\"status\":\"UP\"").doesNotContain("components", "details");
		assertThat(get(this.managementPort, "/actuator/health/readiness").statusCode()).isEqualTo(200);
	}

	/** The API port serves no actuator route: neither health nor, since M5, the engine report. */
	@Test
	void theApiPortServesNoActuatorRoute() throws Exception {
		for (String path : List.of("/actuator/health", "/actuator/health/readiness", "/actuator/engine", "/actuator")) {
			HttpResponse<String> answer = get(this.apiPort, path);
			assertThat(answer.statusCode()).as(path).isEqualTo(404);
			assertThat(answer.body()).as(path).doesNotContain("runningShows", "UP");
		}
	}

	/**
	 * The management port exposes health and, since M5, the engine report (Section 9), nothing else:
	 * the other endpoints, the links page, and Spring's {@code /error} route, which answered {@code 200}
	 * with status 999 there until M5 (M1's review), all answer {@code 404}.
	 */
	@Test
	void theManagementPortExposesNothingButHealthAndTheEngineReport() throws Exception {
		HttpResponse<String> report = get(this.managementPort, "/actuator/engine");
		assertThat(report.statusCode()).isEqualTo(200);
		assertThat(report.body()).contains("\"apiVersion\":1", "\"runningShows\":", "\"idleForMs\":",
				"\"showRanSinceStart\":", "\"shows\":", "\"endedShows\":", "\"stats\":", "\"container\":{",
				"\"firstApiRequestFrom\":");
		// "/actuator" is the endpoint links page, turned off with discovery.
		for (String path : List.of("/actuator", "/actuator/info", "/actuator/env", "/actuator/beans",
				"/actuator/configprops", "/actuator/metrics", "/actuator/loggers", "/actuator/threaddump",
				"/actuator/heapdump", "/actuator/shutdown", "/actuator/engine/x", "/error", "/",
				"/actuator/health/../env", "/actuator/%65ngine")) {
			assertThat(get(this.managementPort, path).statusCode()).as(path).isEqualTo(404);
		}
	}

	/** The management server is a server of its own: Pretend Bank's routes and the API are not on it. */
	@Test
	void theManagementPortServesNoBankOrApiRoutes() throws Exception {
		for (String path : List.of("/bank/charges/00000000-0000-0000-0000-000000000000", "/callbacks/pretend-bank",
				"/api/v1/status", "/api/v1/shows", "/api/v1/shows/00000000-0000-0000-0000-000000000000/state")) {
			assertThat(get(this.managementPort, path).statusCode()).as(path).isEqualTo(404);
		}
	}

	private HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
		return this.http.send(request, HttpResponse.BodyHandlers.ofString());
	}

}
