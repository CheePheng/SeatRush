package dev.seatrush.engine.api;

import java.util.Map;

import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowSettings;
import dev.seatrush.engine.show.TestSettings;

import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The API test context's own beans: the API's shows on a wall clock moved by hand, small show
 * settings, and a route that fails, for {@code 500 internal_error}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class ApiTestConfiguration {

	/** One row of 4 seats (seat 2 is the best, then 3, 1, 4), no bots; the shipped numbers otherwise. */
	static final ShowSettings SETTINGS = TestSettings.with(Map.of("hall.rows", 1L, "hall.seatsPerRow", 4L,
			"bots.count", 0L, "bots.waitingAtDoors", 0L));

	@Bean
	@Primary
	ManualWallClock apiWallClock() {
		return new ManualWallClock();
	}

	@Bean
	@Primary
	ShowSettings apiShowSettings() {
		return SETTINGS;
	}

	/**
	 * An API route that throws, as a bug would: {@code 500 internal_error}, its id logged. In the API's
	 * package, so the API's error handling serves it. Spring registers it as a member of this
	 * configuration; as a test component, the engine's component scan, which reaches the test classes
	 * too, leaves it alone, so other contexts do not get it.
	 */
	@TestComponent
	@RestController
	static class FailingRoute {

		@PostMapping("/api/v1/test-only/fail")
		String fail() {
			throw new IllegalStateException("A failure the API test asked for");
		}

	}

}
