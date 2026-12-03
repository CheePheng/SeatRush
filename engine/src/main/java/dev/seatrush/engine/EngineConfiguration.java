package dev.seatrush.engine;

import java.time.Clock;

import dev.seatrush.engine.bank.PretendBankSettings;
import dev.seatrush.engine.payments.PaymentSettings;

import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.resilience.annotation.EnableResilientMethods;

/**
 * The engine's own beans: the wall clock, the payment and bank settings, the retries of the
 * reconciler's bank calls ({@code @Retryable}, ARCHITECTURE.md 6.4), and the native-image hint for
 * Pretend Bank's migrations.
 */
@Configuration(proxyBeanMethods = false)
@EnableResilientMethods
@ImportRuntimeHints(EngineConfiguration.BankMigrationHints.class)
class EngineConfiguration {

	/**
	 * Wall-clock time for what serves every show: the reconciler's {@code next_check_at}, claims on
	 * idempotency keys, the bank's callbacks. Show time comes from each show's own clock.
	 */
	@Bean
	Clock clock() {
		return Clock.systemUTC();
	}

	@Bean
	PaymentSettings paymentSettings() {
		return PaymentSettings.STANDARD;
	}

	@Bean
	PretendBankSettings pretendBankSettings() {
		return PretendBankSettings.STANDARD;
	}

	/**
	 * Spring Boot's Flyway support registers {@code db/migration/**} for a native image; Pretend
	 * Bank's migrations live in {@code db/bank} (Section 7).
	 */
	static class BankMigrationHints implements RuntimeHintsRegistrar {

		@Override
		public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
			hints.resources().registerPattern("db/bank/**");
		}

	}

}
