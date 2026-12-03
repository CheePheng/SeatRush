package dev.seatrush.engine;

import dev.seatrush.engine.testdb.WithTestDatabase;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The ports and management settings the engine ships with (ARCHITECTURE.md D37), as Spring
 * resolves them, with no test overrides. {@link ManagementPortTests} checks the same settings over
 * HTTP, where the ports are random.
 */
@WithTestDatabase
@SpringBootTest
class ShippedSettingsTests {

	@Autowired
	private Environment environment;

	@Test
	void theApiIsOn8080AndTheManagementServerOn8081() {
		assertThat(this.environment.getProperty("server.port", Integer.class)).isEqualTo(8080);
		assertThat(this.environment.getProperty("management.server.port", Integer.class)).isEqualTo(8081);
	}

	@Test
	void theManagementServerExposesOnlyHealthWithoutDetailsOrALinksPage() {
		assertThat(this.environment.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health");
		assertThat(this.environment.getProperty("management.endpoint.health.show-details")).isEqualTo("never");
		assertThat(this.environment.getProperty("management.endpoints.web.discovery.enabled", Boolean.class))
			.isFalse();
	}

}
