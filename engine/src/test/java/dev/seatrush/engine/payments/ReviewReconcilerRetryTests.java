package dev.seatrush.engine.payments;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * From the third review of M3. ARCHITECTURE.md 6.4 says the reconciler's bank calls use
 * {@code @Retryable}: three tries in all, 200 ms then 400 ms apart with up to 100 ms of jitter,
 * only for {@code BankUnavailableException}. No M3 test checked that a call is tried again at all;
 * without {@code @EnableResilientMethods}, or through a call that bypasses the proxy, every test
 * would still pass. The fault: the bank answers, then the engine sees no usable answer
 * ({@code BankUnavailableException}, thrown from the test client's hook after the real call).
 */
class ReviewReconcilerRetryTests extends PaymentTestSupport {

	@Autowired
	private ReconcilerBank reconcilerBank;

	@Test
	void aReconcilerBankCallThatGetsNoUsableAnswerIsTriedThreeTimesInAll() {
		UUID key = UUID.randomUUID();
		AtomicInteger tries = new AtomicInteger();
		List<Long> triedAt = new CopyOnWriteArrayList<>();
		Runnable noAnswer = new Runnable() {

			@Override
			public void run() {
				tries.incrementAndGet();
				triedAt.add(System.nanoTime());
				// Again on the next try.
				ReviewReconcilerRetryTests.this.bank.afterNextFindChargeOf(key, this);
				throw new BankUnavailableException("a review fault: no usable answer");
			}

		};
		this.bank.afterNextFindChargeOf(key, noAnswer);
		Throwable thrown = catchThrowable(() -> this.reconcilerBank.findCharge(key));
		System.out.println("review: the reconciler's findCharge with no usable answer: " + tries.get() + " tries, gaps "
				+ gapsMs(triedAt) + " ms, then " + thrown);
		assertThat(tries.get()).isEqualTo(3);
		assertThat(thrown).isInstanceOf(BankUnavailableException.class);
		// 200 ms then 400 ms, each with up to 100 ms of jitter either way: margins for the clock's grain.
		List<Long> gaps = gapsMs(triedAt);
		assertThat(gaps.get(0)).isGreaterThanOrEqualTo(90L);
		// Changed in M5 (TASKS.md, "Found in M5"): was 250 ms. Spring scales the jitter by the multiplier
		// and never goes below the base delay, so the second wait is 200 to 599 ms (Spring Framework
		// 7.1.0's ExponentialBackOff, sampled: 12,552 of 100,000 under 250 ms), and this failed whenever
		// it fell under 250 ms (217 and 222 ms in M5's two full runs). The base delay, less the grain.
		assertThat(gaps.get(1)).isGreaterThanOrEqualTo(190L);
	}

	@Test
	void oneFailureThenTheSecondTryAnswers() {
		UUID key = UUID.randomUUID();
		AtomicInteger tries = new AtomicInteger();
		this.bank.afterNextFindChargeOf(key, () -> {
			tries.incrementAndGet();
			throw new BankUnavailableException("a review fault: no usable answer");
		});
		assertThat(this.reconcilerBank.findCharge(key)).isEmpty();
		assertThat(tries.get()).isEqualTo(1);
		// The plain client, on the visitor's path, does not retry.
		this.bank.afterNextFindChargeOf(key, () -> {
			throw new BankUnavailableException("a review fault: no usable answer");
		});
		assertThat(catchThrowable(() -> this.bank.findCharge(key))).isInstanceOf(BankUnavailableException.class);
	}

	private static List<Long> gapsMs(List<Long> at) {
		List<Long> gaps = new java.util.ArrayList<>();
		for (int i = 1; i < at.size(); i++) {
			gaps.add(TimeUnit.NANOSECONDS.toMillis(at.get(i) - at.get(i - 1)));
		}
		return gaps;
	}

}
