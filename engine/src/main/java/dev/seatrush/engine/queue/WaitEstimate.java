package dev.seatrush.engine.queue;

import org.jspecify.annotations.Nullable;

/**
 * A buyer's wait estimate (ARCHITECTURE.md 6.2, D18): the people ahead divided by the rate the queue
 * moves at.
 * @param estimateMs the estimate, in show time; null when the rate is 0 and there is none
 * @param basis where the rate came from
 * @param ratePerSec the rate used, admissions a second of show time (0 with {@link Basis#NONE})
 */
public record WaitEstimate(@Nullable Long estimateMs, Basis basis, double ratePerSec) {

	/** Where an estimate's rate came from ({@code estimateBasis} in the API, {@code buyers.estimate_basis}). */
	public enum Basis {

		/** Admissions over the last 10 s of show time. */
		MEASURED("measured"),

		/** The gate's set rate, before 2 s of history exist. */
		GATE_RATE("gate_rate"),

		/** The rate is 0: the gate is waiting for seats to free up, or for buyers to finish choosing. */
		NONE("none");

		private final String apiName;

		Basis(String apiName) {
			this.apiName = apiName;
		}

		/** As the API and the database write it. */
		public String apiName() {
			return this.apiName;
		}

	}

}
