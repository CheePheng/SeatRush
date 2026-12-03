package dev.seatrush.engine.queue;

import java.util.ArrayDeque;
import java.util.Deque;

import dev.seatrush.engine.queue.WaitEstimate.Basis;

/**
 * The honest wait estimate (ARCHITECTURE.md 6.2, D18): {@code estimateMs = ahead / rate}, where the
 * rate is the admissions over the last 10 s of show time. With less history than that, the window is
 * the time since the doors opened. The window includes both its ends, so an admission at the moment
 * the doors open counts. Until 2 s of history exist, the rate is the gate's set rate
 * ({@code gate_rate}). When no buyer was admitted in the window, the rate is 0, and there is no
 * estimate ({@code none}).
 *
 * <p>It keeps the show times of the admissions in its window. Not thread-safe: the show's conductor
 * owns it, under the show's lock.
 */
public final class WaitEstimator {

	private final long doorsOpenAtMs;

	private final double gateRatePerSec;

	private final long windowMs;

	private final long minHistoryMs;

	/** Admission times, oldest first, within the window of the newest call. */
	private final Deque<Long> admissions = new ArrayDeque<>();

	/**
	 * @param doorsOpenAtMs when the queue starts moving
	 * @param gateRatePerSec the gate's set rate, used until {@code minHistoryMs} of history exist
	 * @param windowMs the window of the measured rate
	 * @param minHistoryMs the history needed before the measured rate is used
	 */
	public WaitEstimator(long doorsOpenAtMs, double gateRatePerSec, long windowMs, long minHistoryMs) {
		if (gateRatePerSec <= 0 || windowMs <= 0 || minHistoryMs <= 0 || minHistoryMs > windowMs) {
			throw new IllegalArgumentException("Invalid estimator: rate " + gateRatePerSec + ", window " + windowMs
					+ " ms, history " + minHistoryMs + " ms");
		}
		this.doorsOpenAtMs = doorsOpenAtMs;
		this.gateRatePerSec = gateRatePerSec;
		this.windowMs = windowMs;
		this.minHistoryMs = minHistoryMs;
	}

	/** Records an admission at {@code showTimeMs}; admissions come in time order. */
	public void admitted(long showTimeMs) {
		this.admissions.addLast(showTimeMs);
	}

	/** The rate the queue moves at now, and where it came from. */
	public WaitEstimate rate(long nowMs) {
		long history = nowMs - this.doorsOpenAtMs;
		if (history < this.minHistoryMs) {
			return new WaitEstimate(null, Basis.GATE_RATE, this.gateRatePerSec);
		}
		long window = Math.min(this.windowMs, history);
		long from = nowMs - window;
		while (!this.admissions.isEmpty() && this.admissions.peekFirst() < from) {
			this.admissions.removeFirst();
		}
		int count = 0;
		for (long at : this.admissions) {
			if (at <= nowMs) {
				count++;
			}
		}
		if (count == 0) {
			return new WaitEstimate(null, Basis.NONE, 0);
		}
		return new WaitEstimate(null, Basis.MEASURED, count * 1000.0 / window);
	}

	/**
	 * The estimate for a buyer with {@code ahead} buyers ahead of them in the queue, now.
	 * @return the estimate, null with {@link Basis#NONE}
	 */
	public WaitEstimate estimate(long nowMs, int ahead) {
		if (ahead < 0) {
			throw new IllegalArgumentException("Buyers ahead: " + ahead);
		}
		WaitEstimate rate = rate(nowMs);
		if (rate.basis() == Basis.NONE) {
			return rate;
		}
		return new WaitEstimate(Math.round(ahead * 1000.0 / rate.ratePerSec()), rate.basis(), rate.ratePerSec());
	}

}
