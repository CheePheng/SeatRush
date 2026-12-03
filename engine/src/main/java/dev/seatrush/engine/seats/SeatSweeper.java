package dev.seatrush.engine.seats;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import dev.seatrush.engine.show.ShowClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One show's sweeper (ARCHITECTURE.md 6.3): a virtual thread that, every second of the show's own
 * time, frees the show's holds that have run out, and puts those changes into the show's own
 * stream. It waits on the show's clock, so it sweeps 8 times as often in wall time while the show
 * fast-forwards.
 *
 * <p>It catches, counts and logs whatever a sweep throws, errors included: a failed sweep is simply
 * repeated a second later, and only {@link #close} ends the sweeper. Expiry never depends on it,
 * since a hold that has run out can be taken at once, swept or not.
 */
public final class SeatSweeper implements AutoCloseable {

	/** One sweep of one show. */
	@FunctionalInterface
	public interface Sweep {

		/** @return the seats it freed */
		List<Integer> sweep(ShowSeats show);

	}

	/** After the first failure in a row, one line for each this many. */
	private static final int LOG_EVERY_FAILURES = 60;

	private static final Duration CLOSE_WAIT = Duration.ofSeconds(10);

	private static final Logger logger = LoggerFactory.getLogger(SeatSweeper.class);

	private final ShowSeats show;

	private final Sweep sweep;

	private final Thread thread;

	/** Guards closed and waiting, so that close() interrupts the thread only while it waits. */
	private final ReentrantLock state = new ReentrantLock();

	private boolean closed;

	private boolean waiting;

	private final AtomicLong sweeps = new AtomicLong();

	private final AtomicLong failures = new AtomicLong();

	private volatile long lastSweepAtMs = -1;

	/** Read when the sweeper starts, on the starting thread, so that the first sweep is one sweep interval after that. */
	private final long firstSweepAtMs;

	private SeatSweeper(ShowSeats show, Sweep sweep) {
		this.show = show;
		this.sweep = sweep;
		this.firstSweepAtMs = show.clock().nowMs() + show.settings().sweepEveryMs();
		this.thread = Thread.ofVirtual().name("sweeper-" + show.showId()).unstarted(this::run);
	}

	/** Starts the show's sweeper on {@link SeatService#sweep}. */
	public static SeatSweeper start(SeatService seats, ShowSeats show) {
		return start(show, seats::sweep);
	}

	/** Starts a sweeper that runs {@code sweep} every {@code sweepEveryMs} of the show's time. */
	public static SeatSweeper start(ShowSeats show, Sweep sweep) {
		SeatSweeper sweeper = new SeatSweeper(show, sweep);
		sweeper.thread.start();
		return sweeper;
	}

	/** Sweeps that finished. */
	public long sweeps() {
		return this.sweeps.get();
	}

	/** Sweeps that failed, with an exception or an error. */
	public long failures() {
		return this.failures.get();
	}

	/** The show time at which the newest finished sweep started, -1 before the first. */
	public long lastSweepAtMs() {
		return this.lastSweepAtMs;
	}

	private void run() {
		ShowClock clock = this.show.clock();
		long every = this.show.settings().sweepEveryMs();
		long next = this.firstSweepAtMs;
		long failuresInARow = 0;
		while (awaitShowTime(clock, next)) {
			long at = clock.nowMs();
			try {
				this.sweep.sweep(this.show);
				// The time first, so that whoever sees the new count also sees its time.
				this.lastSweepAtMs = at;
				this.sweeps.incrementAndGet();
				if (failuresInARow > 0) {
					logger.info("Show {}: sweeps work again, after {} failed in a row", this.show.showId(), failuresInARow);
				}
				failuresInARow = 0;
			}
			catch (Throwable ex) {
				// Errors too (a class that fails to initialize, a feature a native image lacks, a
				// lack of memory): only close() ends the sweeper, or the show is never swept again.
				this.failures.incrementAndGet();
				failuresInARow++;
				if (failuresInARow == 1) {
					logger.warn("Show {}: the sweep at {} ms of show time failed; it runs again {} ms later",
							this.show.showId(), at, every, ex);
				}
				else if (failuresInARow % LOG_EVERY_FAILURES == 0) {
					logger.warn("Show {}: {} sweeps in a row have failed, the newest with {}", this.show.showId(),
							failuresInARow, ex.toString());
				}
			}
			next = at + every;
		}
	}

	/** Waits for the next sweep's time. False once the sweeper is closed. */
	private boolean awaitShowTime(ShowClock clock, long showTimeMs) {
		this.state.lock();
		try {
			if (this.closed) {
				return false;
			}
			this.waiting = true;
		}
		finally {
			this.state.unlock();
		}
		try {
			clock.awaitShowTime(showTimeMs);
		}
		catch (InterruptedException ex) {
			return false;
		}
		finally {
			this.state.lock();
			try {
				this.waiting = false;
				// An interrupt that came after the wait ended must not reach the sweep's JDBC calls:
				// on a virtual thread, an interrupt closes a socket it blocks on.
				Thread.interrupted();
			}
			finally {
				this.state.unlock();
			}
		}
		this.state.lock();
		try {
			return !this.closed;
		}
		finally {
			this.state.unlock();
		}
	}

	/** Stops the sweeper, letting a sweep in progress finish, and waits for the thread to end. */
	@Override
	public void close() {
		this.state.lock();
		try {
			this.closed = true;
			if (this.waiting) {
				this.thread.interrupt();
			}
		}
		finally {
			this.state.unlock();
		}
		try {
			if (!this.thread.join(CLOSE_WAIT)) {
				logger.warn("Show {}: the sweeper did not stop within {}", this.show.showId(), CLOSE_WAIT);
			}
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
