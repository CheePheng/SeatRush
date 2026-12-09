package dev.seatrush.engine;

import java.time.Clock;
import java.util.List;

import dev.seatrush.engine.bank.PretendBankSettings;
import dev.seatrush.engine.payments.PaymentSettings;
import dev.seatrush.engine.show.ShowSettings;
import dev.seatrush.engine.show.WallClock;

import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.resilience.annotation.EnableResilientMethods;

/**
 * The engine's own beans: the wall clock, the show settings ({@code shared/show-settings.json}, D32)
 * and the payment and bank settings read from them, the retries of the reconciler's bank calls
 * ({@code @Retryable}, ARCHITECTURE.md 6.4), Flyway's list of migrations, and the native-image hints
 * for Pretend Bank's migrations and the settings file.
 */
@Configuration(proxyBeanMethods = false)
@EnableResilientMethods
@ImportRuntimeHints(EngineConfiguration.ResourceHints.class)
class EngineConfiguration {

	/**
	 * Flyway runs the migrations named in {@link ListedMigrations} and looks for no Java migration, so
	 * it lists no classpath folder, which the native image cannot do (Section 9).
	 */
	@Bean
	FlywayConfigurationCustomizer listedMigrations() {
		return (configuration) -> configuration
			.resourceProvider(new ListedMigrations(configuration.getClassLoader(), configuration.getEncoding()))
			.javaMigrationClassProvider(List::of);
	}

	/**
	 * Wall-clock time for what serves every show: the reconciler's {@code next_check_at}, claims on
	 * idempotency keys, the bank's callbacks. Show time comes from each show's own clock.
	 */
	@Bean
	Clock clock() {
		return Clock.systemUTC();
	}

	/**
	 * The wall time the API's shows run on (M5): their show clocks, their 30-minute ceiling, the quiet
	 * rule and the visitor's pause, and the engine report's idle time. The system's; tests of the API
	 * move one by hand.
	 */
	@Bean
	WallClock showWallClock() {
		return WallClock.system();
	}

	/** The settings the engine ships with, from {@code shared/show-settings.json}. */
	@Bean
	ShowSettings showSettings() {
		return ShowSettings.standard();
	}

	@Bean
	PaymentSettings paymentSettings(ShowSettings showSettings) {
		return PaymentSettings.from(showSettings);
	}

	@Bean
	PretendBankSettings pretendBankSettings(ShowSettings showSettings) {
		return PretendBankSettings.from(showSettings);
	}

	/**
	 * Resources a native image must include. Spring Boot's Flyway support registers
	 * {@code db/migration/**}; Pretend Bank's migrations live in {@code db/bank} (Section 7), and the
	 * show settings are read from the classpath ({@link ShowSettings#RESOURCE}).
	 */
	static class ResourceHints implements RuntimeHintsRegistrar {

		@Override
		public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
			hints.resources().registerPattern("db/bank/**");
			hints.resources().registerPattern(ShowSettings.RESOURCE);
		}

	}

}
