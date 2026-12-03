package dev.seatrush.engine.show;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * A show's own clock (ARCHITECTURE.md 6.1, D10): show time, in milliseconds since the show was
 * created. It runs at wall-clock speed, or 8 times faster while the visitor fast-forwards. Every
 * timer of the show waits on it ({@link #awaitShowTime}), and every SQL statement of the show gets
 * {@code :now} from it ({@link #nowMs}), never from the database's {@code now()}.
 *
 * <p>Each show has its own clock, so two shows running at once can be at different show times.
 * That is why every statement that compares a {@code *_ms} column with {@code :now} also filters
 * on {@code show_id}.
 *
 * <p>A speed change keeps the show time it happens at, and wakes every thread waiting on the
 * clock, so each one works out its wake-up time again at the new speed.
 */
public final class ShowClock {

	/** Show time runs at wall-clock speed. */
	public static final int NORMAL_SPEED = 1;

	/** Show time runs 8 times faster, while the visitor fast-forwards (6.2). */
	public static final int FAST_FORWARD_SPEED = 8;

	private static final long NANOS_PER_MS = 1_000_000L;

	private final WallClock wall;

	private final ReentrantLock lock = new ReentrantLock();

	/** Signalled on a speed change, and when a clock moved by hand moves. */
	private final Condition changed = this.lock.newCondition();

	// Guarded by lock. Show time, in nanoseconds, is anchorShowNanos + (wall - anchorWallNanos) * speed.
	private long anchorWallNanos;

	private long anchorShowNanos;

	private int speed = NORMAL_SPEED;

	/** A clock at show time 0, at normal speed. */
	public ShowClock(WallClock wall) {
		this.wall = wall;
		this.anchorWallNanos = wall.nanos();
		this.anchorShowNanos = 0;
		wall.onMove(this::wakeWaiters);
	}

	/** Show time now, in milliseconds. It never goes back. */
	public long nowMs() {
		this.lock.lock();
		try {
			return Math.floorDiv(showNanosAt(this.wall.nanos()), NANOS_PER_MS);
		}
		finally {
			this.lock.unlock();
		}
	}

	/** {@link #NORMAL_SPEED} or {@link #FAST_FORWARD_SPEED}. */
	public int speed() {
		this.lock.lock();
		try {
			return this.speed;
		}
		finally {
			this.lock.unlock();
		}
	}

	/**
	 * Changes the speed from now on, keeping the current show time, and wakes every waiting thread.
	 * @param speed {@link #NORMAL_SPEED} or {@link #FAST_FORWARD_SPEED}
	 */
	public void setSpeed(int speed) {
		if (speed != NORMAL_SPEED && speed != FAST_FORWARD_SPEED) {
			throw new IllegalArgumentException("Speed is " + NORMAL_SPEED + " or " + FAST_FORWARD_SPEED + ", not " + speed);
		}
		this.lock.lock();
		try {
			long wallNow = this.wall.nanos();
			this.anchorShowNanos = showNanosAt(wallNow);
			this.anchorWallNanos = wallNow;
			this.speed = speed;
			this.changed.signalAll();
		}
		finally {
			this.lock.unlock();
		}
	}

	/**
	 * Waits until show time reaches {@code showTimeMs}, returning at once if it already has. The
	 * wait follows speed changes made while it waits.
	 * @throws InterruptedException if the thread is interrupted while it waits
	 */
	public void awaitShowTime(long showTimeMs) throws InterruptedException {
		long target = Math.multiplyExact(showTimeMs, NANOS_PER_MS);
		this.lock.lockInterruptibly();
		try {
			while (true) {
				long left = target - showNanosAt(this.wall.nanos());
				if (left <= 0) {
					return;
				}
				long wallNanos = Math.ceilDiv(left, this.speed);
				this.changed.awaitNanos(Math.max(1, this.wall.realWaitNanos(wallNanos)));
			}
		}
		finally {
			this.lock.unlock();
		}
	}

	/**
	 * Waits until show time reaches {@code showTimeMs}, or until {@code stop} says so: the show's
	 * threads (its conductor and its bots) wait this way, so that ending a show never interrupts a
	 * thread, which on a virtual thread would close a socket it blocks on. Whoever makes
	 * {@code stop} true calls {@link #wakeAll()}, and the waiting threads look at it again at once.
	 * {@code stop} runs under the clock's own lock, so it must take no lock itself: it reads a
	 * volatile flag.
	 * @return true once show time has reached {@code showTimeMs}, false if {@code stop} said so first
	 * @throws InterruptedException if the thread is interrupted while it waits
	 */
	public boolean awaitShowTime(long showTimeMs, BooleanSupplier stop) throws InterruptedException {
		long target = Math.multiplyExact(showTimeMs, NANOS_PER_MS);
		this.lock.lockInterruptibly();
		try {
			while (true) {
				if (stop.getAsBoolean()) {
					return false;
				}
				long left = target - showNanosAt(this.wall.nanos());
				if (left <= 0) {
					return true;
				}
				long wallNanos = Math.ceilDiv(left, this.speed);
				this.changed.awaitNanos(Math.max(1, this.wall.realWaitNanos(wallNanos)));
			}
		}
		finally {
			this.lock.unlock();
		}
	}

	/** Wakes every thread waiting on this clock, so each one looks at its time, and its stop, again. */
	public void wakeAll() {
		wakeWaiters();
	}

	/** The wall clock this show clock runs on. */
	public WallClock wall() {
		return this.wall;
	}

	private long showNanosAt(long wallNanos) {
		return this.anchorShowNanos + (wallNanos - this.anchorWallNanos) * this.speed;
	}

	private void wakeWaiters() {
		this.lock.lock();
		try {
			this.changed.signalAll();
		}
		finally {
			this.lock.unlock();
		}
	}

}
