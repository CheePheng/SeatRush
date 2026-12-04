package dev.seatrush.engine.payments;

import java.util.Optional;
import java.util.UUID;

import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Component;

/**
 * The reconciler's bank calls (ARCHITECTURE.md 6.4): {@link BankClient}'s, retried with Spring
 * Framework 7's {@code @Retryable} when the bank gives no usable answer. Three tries in all (the
 * first and two retries), 200 ms then 400 ms apart, with 100 ms of jitter, which Spring scales by the
 * multiplier and never lets go below the base delay: the first wait is 200 to 299 ms, the second 200
 * to 599 ms (sampled in M5, ARCHITECTURE.md 6.4). Every call here is
 * safe to repeat: a status query, a keyed void, a keyed refund. The reconciler's 30 s lease
 * outlasts three tries of at most 5 s each. Other failures are not retried.
 */
@Component
public class ReconcilerBank {

	private final BankClient bank;

	public ReconcilerBank(BankClient bank) {
		this.bank = bank;
	}

	@Retryable(includes = BankUnavailableException.class, maxRetries = 2, delay = 200, jitter = 100, multiplier = 2)
	public Optional<BankCharge> findCharge(UUID key) {
		return this.bank.findCharge(key);
	}

	@Retryable(includes = BankUnavailableException.class, maxRetries = 2, delay = 200, jitter = 100, multiplier = 2)
	public BankCharge voidCharge(UUID key) {
		return this.bank.voidCharge(key);
	}

	@Retryable(includes = BankUnavailableException.class, maxRetries = 2, delay = 200, jitter = 100, multiplier = 2)
	public BankRefund refund(UUID key) {
		return this.bank.refund(key);
	}

}
