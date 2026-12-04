package dev.seatrush.engine.show;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

import org.jspecify.annotations.Nullable;

import org.springframework.stereotype.Component;

/**
 * How long seat requests take inside the engine since it started: every hold, the visitor's and the
 * bots', from the call into the seat service to its answer (Appendix A's "95 in 100 seat requests
 * answered within {12} ms, measured inside the server"). The engine report carries the count and the
 * 95th percentile (M5).
 *
 * <p>Times go into buckets of one millisecond up to {@value #BUCKETS} ms, and one bucket for anything
 * longer; the percentile is the upper edge of the bucket it falls in, so it is never under the real
 * value and at most 1 ms over it (or "over {@value #BUCKETS} ms").
 */
@Component
public class SeatRequestTimes {

	/** Buckets of 1 ms: [0, 1), [1, 2) ... [BUCKETS - 1, BUCKETS), then one for BUCKETS ms and over. */
	static final int BUCKETS = 10_000;

	private final AtomicLongArray counts = new AtomicLongArray(BUCKETS + 1);

	private final LongAdder total = new LongAdder();

	/** Records one request's time. */
	public void record(long nanos) {
		long ms = TimeUnit.NANOSECONDS.toMillis(Math.max(0, nanos));
		this.counts.incrementAndGet((int) Math.min(ms, BUCKETS));
		this.total.increment();
	}

	/** Requests recorded. */
	public long count() {
		return this.total.sum();
	}

	/**
	 * The 95th percentile, in whole ms: the smallest bucket edge under which at least 95 in 100 of the
	 * requests fall; null before any request.
	 */
	public @Nullable Long p95Ms() {
		long[] snapshot = new long[BUCKETS + 1];
		long all = 0;
		for (int i = 0; i <= BUCKETS; i++) {
			snapshot[i] = this.counts.get(i);
			all += snapshot[i];
		}
		if (all == 0) {
			return null;
		}
		long needed = (all * 95 + 99) / 100;
		long seen = 0;
		for (int i = 0; i <= BUCKETS; i++) {
			seen += snapshot[i];
			if (seen >= needed) {
				return (long) i + 1;
			}
		}
		return (long) BUCKETS + 1;
	}

}
