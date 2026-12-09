package dev.seatrush.engine.report;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The first API request's address in the engine report (Step 2, M9): only an address that cannot be a visitor's is
 * reported as it is, and only the first request's.
 */
class FirstApiRequestTests {

	@Test
	void keepsTheFirstRequestOnly() {
		FirstApiRequest first = new FirstApiRequest();
		assertThat(first.from()).isNull();
		assertThat(first.record("10.0.0.5")).isTrue();
		assertThat(first.record("10.0.0.6")).isFalse();
		assertThat(first.from()).isEqualTo("10.0.0.5");
	}

	@Test
	void reportsOnlyAddressesThatCannotBeAVisitors() {
		for (String local : new String[] { "127.0.0.1", "10.1.2.3", "172.16.0.9", "192.168.1.1", "169.254.1.1",
				"100.64.0.1", "100.127.255.254", "0:0:0:0:0:0:0:1", "fe80:0:0:0:0:0:0:1", "fd00:0:0:0:0:0:0:1" }) {
			assertThat(FirstApiRequest.describe(local)).as(local).isEqualTo(local);
		}
		assertThat(FirstApiRequest.describe("::1")).isEqualTo("0:0:0:0:0:0:0:1");
		for (String visitor : new String[] { "203.0.113.7", "100.128.0.1", "8.8.8.8", "2001:db8::1", "not an address" }) {
			assertThat(FirstApiRequest.describe(visitor)).as(visitor).isEqualTo(FirstApiRequest.PUBLIC);
		}
	}

}
