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

	@Test
	void theApiPortDoesNotServeHealth() throws Exception {
		assertThat(get(this.apiPort, "/actuator/health").statusCode()).isEqualTo(404);
	}

	@Test
	void theManagementPortExposesNothingButHealth() throws Exception {
		// "/actuator" is the endpoint links page, turned off with discovery.
		for (String path : List.of("/actuator", "/actuator/info", "/actuator/env", "/actuator/beans",
				"/actuator/configprops", "/actuator/metrics", "/actuator/loggers", "/actuator/threaddump",
				"/actuator/heapdump")) {
			assertThat(get(this.managementPort, path).statusCode()).as(path).isEqualTo(404);
		}
	}

	/** The management server is a server of its own: Pretend Bank's routes and the API are not on it. */
	@Test
	void theManagementPortServesNoBankOrApiRoutes() throws Exception {
		for (String path : List.of("/bank/charges/00000000-0000-0000-0000-000000000000", "/callbacks/pretend-bank",
				"/api/v1/status")) {
			assertThat(get(this.managementPort, path).statusCode()).as(path).isEqualTo(404);
		}
	}

	private HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
		return this.http.send(request, HttpResponse.BodyHandlers.ofString());
	}

}
