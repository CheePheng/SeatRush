package dev.seatrush.engine;

import java.time.Clock;

import dev.seatrush.engine.bank.PretendBankSettings;
import dev.seatrush.engine.payments.PaymentSettings;
import dev.seatrush.engine.show.ShowSettings;

import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.resilience.annotation.EnableResilientMethods;

/**
 * The engine's own beans: the wall clock, the show settings ({@code shared/show-settings.json}, D32)
 * and the payment and bank settings read from them, the retries of the reconciler's bank calls
 * ({@code @Retryable}, ARCHITECTURE.md 6.4), and the native-image hints for Pretend Bank's
 * migrations and the settings file.
 */
@Configuration(proxyBeanMethods = false)
@EnableResilientMethods
@ImportRuntimeHints(EngineConfiguration.ResourceHints.class)
class EngineConfiguration {

	/**
	 * Wall-clock time for what serves every show: the reconciler's {@code next_check_at}, claims on
	 * idempotency keys, the bank's callbacks. Show time comes from each show's own clock.
	 */
	@Bean
	Clock clock() {
		return Clock.systemUTC();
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
