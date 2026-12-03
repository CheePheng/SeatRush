package dev.seatrush.engine.show;

/**
 * The wall time that show clocks run on: {@link #system()} in the engine, and a clock moved by
 * hand in tests ({@code ManualWallClock}).
 */
public interface WallClock {

	/** Wall time in nanoseconds. Only the difference between two readings means anything. */
	long nanos();

	/**
	 * How long, in real nanoseconds, a thread that needs this clock to move on by {@code wallNanos}
	 * waits before it looks again. The system clock moves with real time, so that is the same
	 * amount; a clock moved by hand returns a short interval, and wakes waiting threads itself when
	 * it is moved ({@link #onMove}).
	 */
	default long realWaitNanos(long wallNanos) {
		return wallNanos;
	}

	/**
	 * Asks the clock to run {@code listener} each time it is moved by hand, so that threads waiting on
	 * a show clock look at the time again at once. Nothing moves the system clock by hand, so it
	 * ignores the listener.
	 */
	default void onMove(Runnable listener) {
	}

	/** Real time, from {@link System#nanoTime()}. */
	static WallClock system() {
		return System::nanoTime;
	}

}
