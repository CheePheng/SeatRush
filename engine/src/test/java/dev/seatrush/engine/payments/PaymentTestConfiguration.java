package dev.seatrush.engine.payments;

import java.time.Instant;

import dev.seatrush.engine.web.PretendBankConnector;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** The payment test context's own beans: a wall clock moved by hand, and the bank client with faults. */
@TestConfiguration(proxyBeanMethods = false)
public class PaymentTestConfiguration {

	@Bean
	@Primary
	MutableClock testClock() {
		return new MutableClock(Instant.parse("2026-12-03T12:00:00Z"));
	}

	@Bean
	@Primary
	FaultyBank faultyBank(PretendBankConnector connector, PaymentSettings settings, JsonMapper jsonMapper) {
		return new FaultyBank(connector, settings, jsonMapper);
	}

}
