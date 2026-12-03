package dev.seatrush.engine.jobs;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The loop behind the reconciler and the bank's callback sender. */
class BackgroundLoopTests {

	/** A run that throws, an Error included, is counted, and the loop goes on. */
	@Test
	void aRunThatFailsWithAnErrorIsCountedAndTheNextRunHappens() throws Exception {
		BackgroundLoop loop = new BackgroundLoop("A test loop");
		AtomicInteger calls = new AtomicInteger();
		CountDownLatch third = new CountDownLatch(3);
		loop.start("test-loop", Duration.ofMillis(10), () -> {
			calls.incrementAndGet();
			third.countDown();
			if (calls.get() == 1) {
				throw new NoClassDefFoundError("a class the job uses (a test fault)");
			}
			if (calls.get() == 2) {
				throw new IllegalStateException("a test fault");
			}
		});
		try {
			assertThat(third.await(10, TimeUnit.SECONDS)).isTrue();
		}
		finally {
			loop.stop();
		}
		assertThat(loop.failures()).isEqualTo(2);
		assertThat(loop.runs()).isGreaterThanOrEqualTo(3);
		assertThat(loop.isRunning()).isFalse();
	}

	/** Stopping lets a run in progress finish, uninterrupted, and waits for it. */
	@Test
	void stoppingWaitsForARunInProgressWithoutInterruptingIt() throws Exception {
		BackgroundLoop loop = new BackgroundLoop("A test loop");
		CountDownLatch running = new CountDownLatch(1);
		AtomicBoolean interrupted = new AtomicBoolean();
		AtomicBoolean finished = new AtomicBoolean();
		loop.start("test-loop", Duration.ofMillis(10), () -> {
			if (finished.get()) {
				return;
			}
			running.countDown();
			try {
				Thread.sleep(300);
			}
			catch (InterruptedException ex) {
				interrupted.set(true);
			}
			finished.set(true);
		});
		assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();
		loop.stop();
		assertThat(finished).isTrue();
		assertThat(interrupted).isFalse();
		long runsAfterStop = loop.runs();
		Thread.sleep(100);
		assertThat(loop.runs()).isEqualTo(runsAfterStop);
	}

}
