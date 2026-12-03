package dev.seatrush.engine.jobs;

import java.time.Duration;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs one job again and again on a virtual thread, a fixed wall-clock interval after each run
 * ended: the payment reconciler and Pretend Bank's callback sender. Like each show's sweeper, it
 * catches, counts and logs whatever a run throws, errors included, so a failed run is simply
 * repeated; only {@link #stop} ends it.
 *
 * <p>{@link #stop} never interrupts a run in progress: on a virtual thread an interrupt closes the
 * socket a JDBC or HTTP call is blocked on. It wakes the thread only while it waits between runs,
 * then waits for the thread to end.
 *
 * <p>A thread loops only for the start that made it. A start that comes while a stop still waits
 * for a run in progress, or after a stop that gave up waiting, gets a thread of its own, and the
 * old thread ends once its run ends instead of looping beside the new one. (Changed after M3's
 * review: both threads read one "running" flag, which the new start had set again.)
 */
public final class BackgroundLoop {

	/** After the first failure in a row, one line for each this many. */
	private static final int LOG_EVERY_FAILURES = 60;

	private static final Duration STOP_WAIT = Duration.ofSeconds(30);

	private static final Logger logger = LoggerFactory.getLogger(BackgroundLoop.class);

	private final String name;

	private final ReentrantLock lock = new ReentrantLock();

	private final Condition stopping = this.lock.newCondition();

	// Guarded by lock.
	private boolean running;

	/** Counts the starts. A thread loops while the loop runs and the newest start is its own. */
	private long generation;

	private @Nullable Thread thread;

	private long runs;

	private long failures;

	/** @param name what the job is called in the log */
	public BackgroundLoop(String name) {
		this.name = name;
	}

	/** Starts the loop, unless it runs already. */
	public void start(String threadName, Duration every, Runnable job) {
		this.lock.lock();
		try {
			if (this.running) {
				return;
			}
			this.running = true;
			long number = ++this.generation;
			this.thread = Thread.ofVirtual().name(threadName).start(() -> run(number, every, job));
		}
		finally {
			this.lock.unlock();
		}
	}

	/**
	 * Stops the loop, letting a run in progress finish, and waits for its thread to end, at most
	 * 30 s. A thread still in its run then ends after it, even if the loop has been started again.
	 */
	public void stop() {
		Thread ending;
		this.lock.lock();
		try {
			this.running = false;
			this.stopping.signalAll();
			ending = this.thread;
			this.thread = null;
		}
		finally {
			this.lock.unlock();
		}
		if (ending != null && ending != Thread.currentThread()) {
			try {
				if (!ending.join(STOP_WAIT)) {
					logger.warn("{} did not stop within {}", this.name, STOP_WAIT);
				}
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}
	}

	public boolean isRunning() {
		this.lock.lock();
		try {
			return this.running;
		}
		finally {
			this.lock.unlock();
		}
	}

	/** Runs that finished, with or without a failure. */
	public long runs() {
		this.lock.lock();
		try {
			return this.runs;
		}
		finally {
			this.lock.unlock();
		}
	}

	/** Runs that threw. */
	public long failures() {
		this.lock.lock();
		try {
			return this.failures;
		}
		finally {
			this.lock.unlock();
		}
	}

	private void run(long number, Duration every, Runnable job) {
		long failuresInARow = 0;
		while (waitUntilDue(number, every)) {
			Throwable failed = null;
			try {
				job.run();
			}
			catch (Throwable ex) {
				failed = ex;
			}
			this.lock.lock();
			try {
				this.runs++;
				if (failed != null) {
					this.failures++;
				}
			}
			finally {
				this.lock.unlock();
			}
			if (failed == null) {
				if (failuresInARow > 0) {
					logger.info("{} works again, after {} failed runs in a row", this.name, failuresInARow);
				}
				failuresInARow = 0;
			}
			else {
				failuresInARow++;
				if (failuresInARow == 1) {
					logger.warn("{} failed; it runs again in {}", this.name, every, failed);
				}
				else if (failuresInARow % LOG_EVERY_FAILURES == 0) {
					logger.warn("{}: {} runs in a row have failed, the newest with {}", this.name, failuresInARow,
							failed.toString());
				}
			}
		}
	}

	/** Waits one interval. False once the loop is stopped, or started again by a newer start. */
	private boolean waitUntilDue(long number, Duration every) {
		long left = every.toNanos();
		this.lock.lock();
		try {
			while (stillMine(number) && left > 0) {
				try {
					left = this.stopping.awaitNanos(left);
				}
				catch (InterruptedException ex) {
					// Nothing interrupts it on purpose; carry on waiting, or stop if stopped.
					Thread.interrupted();
				}
			}
			return stillMine(number);
		}
		finally {
			this.lock.unlock();
		}
	}

	/** Whether the loop runs, for the start that made this thread. Called with the lock held. */
	private boolean stillMine(long number) {
		return this.running && this.generation == number;
	}

}
