package dev.seatrush.engine.web;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The port filter's table (ARCHITECTURE.md D37), without a server: which path may pass on which port. */
class LocalPortFilterTests {

	private static final int API = 8080;

	private static final int BANK = 8090;

	@Test
	void theApiPortPassesTheApiOnly() {
		assertThat(allowed(API, "/api/v1/shows")).isTrue();
		assertThat(allowed(API, "/api/v1/shows/x/payments")).isTrue();
		for (String path : new String[] { "/bank/charges", "/bank/charges/x", "/callbacks/pretend-bank", "/error", "/",
				"/api/v2/shows", "/api/v1", "/actuator/health" }) {
			assertThat(allowed(API, path)).as(path).isFalse();
		}
	}

	@Test
	void theBanksPortPassesTheBankAndItsCallbackRouteOnly() {
		assertThat(allowed(BANK, "/bank/charges")).isTrue();
		assertThat(allowed(BANK, "/bank/payers/p/charges")).isTrue();
		assertThat(allowed(BANK, "/callbacks/pretend-bank")).isTrue();
		for (String path : new String[] { "/api/v1/shows", "/callbacks/pretend-bank/x", "/callbacks", "/error", "/",
				"/bank" }) {
			assertThat(allowed(BANK, path)).as(path).isFalse();
		}
	}

	/** A raw path that differs from the routed one never passes, whatever it routes to. */
	@Test
	void aPathThatIsNotInItsPlainFormNeverPasses() {
		assertThat(LocalPortFilter.allowed(API, "/api/v1/../v1/shows", "/api/v1/shows", BANK)).isFalse();
		assertThat(LocalPortFilter.allowed(BANK, "/bank/%63harges", "/bank/charges", BANK)).isFalse();
		assertThat(LocalPortFilter.allowed(API, "/api/v1/shows;x=1", "/api/v1/shows", BANK)).isFalse();
	}

	/** With no bank connector listening (no web server), every port is the API's. */
	@Test
	void withoutTheBanksConnectorOnlyTheApiPasses() {
		assertThat(LocalPortFilter.allowed(BANK, "/bank/charges", "/bank/charges", -1)).isFalse();
		assertThat(LocalPortFilter.allowed(BANK, "/api/v1/shows", "/api/v1/shows", -1)).isTrue();
	}

	private static boolean allowed(int port, String path) {
		return LocalPortFilter.allowed(port, path, path, BANK);
	}

}
