package dev.seatrush.engine.jobs;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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

	/**
	 * A start while a stop still waits for a run in progress (from M3's review; the same holds for a
	 * start after a stop whose wait ran out): the old thread ends once that run ends, and only the new
	 * one runs the job. Before, the old thread read the one "running" flag, which the start had set
	 * again, and went on looping beside the new thread.
	 */
	@Test
	void aStartWhileAStopWaitsForARunLeavesOnlyTheNewThreadRunning() throws Exception {
		BackgroundLoop loop = new BackgroundLoop("A test loop");
		CountDownLatch inFirstRun = new CountDownLatch(1);
		CountDownLatch endFirstRun = new CountDownLatch(1);
		AtomicReference<Thread> firstThread = new AtomicReference<>();
		AtomicBoolean restarted = new AtomicBoolean();
		Set<String> ranAfterTheStart = ConcurrentHashMap.newKeySet();
		Runnable job = () -> {
			if (firstThread.compareAndSet(null, Thread.currentThread())) {
				inFirstRun.countDown();
				try {
					endFirstRun.await(30, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				return;
			}
			if (restarted.get()) {
				ranAfterTheStart.add(Thread.currentThread().getName());
			}
		};
		loop.start("test-loop-old", Duration.ofMillis(10), job);
		ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
		try {
			assertThat(inFirstRun.await(10, TimeUnit.SECONDS)).isTrue();
			// The stop waits for the run in progress, on a thread of its own.
			Future<?> stopping = executor.submit(loop::stop);
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
			while (loop.isRunning() && System.nanoTime() < deadline) {
				Thread.sleep(5);
			}
			assertThat(loop.isRunning()).isFalse();
			restarted.set(true);
			loop.start("test-loop-new", Duration.ofMillis(10), job);
			endFirstRun.countDown();
			assertThat(firstThread.get().join(Duration.ofSeconds(10)))
				.as("the old thread ends once its run in progress ends")
				.isTrue();
			stopping.get(10, TimeUnit.SECONDS);
			assertThat(loop.isRunning()).isTrue();
			deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
			while (ranAfterTheStart.isEmpty() && System.nanoTime() < deadline) {
				Thread.sleep(5);
			}
			Thread.sleep(100);
			assertThat(ranAfterTheStart).containsOnly("test-loop-new");
		}
		finally {
			endFirstRun.countDown();
			loop.stop();
			executor.shutdownNow();
		}
		assertThat(loop.isRunning()).isFalse();
	}

}
