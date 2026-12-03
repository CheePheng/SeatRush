package dev.seatrush.engine.show;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A wall clock for tests that moves only when {@link #advance} moves it. Every show clock built on
 * it moves with it, each at its own speed, and threads waiting on those clocks wake at once.
 */
public final class ManualWallClock implements WallClock {

	/** How often a waiting thread looks again on its own; {@link #advance} wakes it at once anyway. */
	private static final long LOOK_AGAIN_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

	private final AtomicLong nanos = new AtomicLong();

	private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

	@Override
	public long nanos() {
		return this.nanos.get();
	}

	@Override
	public long realWaitNanos(long wallNanos) {
		return LOOK_AGAIN_NANOS;
	}

	@Override
	public void onMove(Runnable listener) {
		this.listeners.add(listener);
	}

	/** Moves wall time on, and wakes every thread waiting on a show clock built on this clock. */
	public void advance(Duration duration) {
		if (duration.isNegative()) {
			throw new IllegalArgumentException("Wall time never goes back: " + duration);
		}
		this.nanos.addAndGet(duration.toNanos());
		this.listeners.forEach(Runnable::run);
	}

	/** {@link #advance(Duration)} by a number of milliseconds. */
	public void advanceMs(long ms) {
		advance(Duration.ofMillis(ms));
	}

}
