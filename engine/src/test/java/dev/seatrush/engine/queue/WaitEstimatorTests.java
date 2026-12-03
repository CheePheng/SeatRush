package dev.seatrush.engine.queue;

import dev.seatrush.engine.queue.WaitEstimate.Basis;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The honest wait estimate (ARCHITECTURE.md 6.2, D18): people ahead divided by the admissions a
 * second over the last 10 s of show time; the gate's set rate until 2 s of history exist; no
 * estimate when the rate is 0.
 */
class WaitEstimatorTests {

	static final long DOORS = 3_000;

	private final WaitEstimator estimator = new WaitEstimator(DOORS, 12, 10_000, 2_000);

	@Test
	void beforeTwoSecondsOfHistoryTheGatesRateIsUsed() {
		WaitEstimate atDoors = this.estimator.estimate(DOORS, 183);
		assertThat(atDoors.basis()).isEqualTo(Basis.GATE_RATE);
		// 183 ahead at 12 a second: 15.25 s.
		assertThat(atDoors.estimateMs()).isEqualTo(15_250);
		for (long at = DOORS; at < DOORS + 1_999; at += 100) {
			this.estimator.admitted(at);
		}
		assertThat(this.estimator.estimate(DOORS + 1_999, 12).basis()).isEqualTo(Basis.GATE_RATE);
		assertThat(this.estimator.estimate(DOORS + 1_999, 12).estimateMs()).isEqualTo(1_000);
	}

	@Test
	void afterThatTheRateIsMeasuredOverTheHistorySoFar() {
		// 20 admissions in the first 4 s: 5 a second.
		for (int i = 0; i < 20; i++) {
			this.estimator.admitted(DOORS + i * 200L);
		}
		WaitEstimate estimate = this.estimator.estimate(DOORS + 4_000, 50);
		assertThat(estimate.basis()).isEqualTo(Basis.MEASURED);
		assertThat(estimate.ratePerSec()).isCloseTo(5.0, within(1e-9));
		assertThat(estimate.estimateMs()).isEqualTo(10_000);
	}

	@Test
	void theWindowIsTheLastTenSeconds() {
		// 6 a second for 20 s, then 2 a second for 10 s.
		long at = DOORS;
		for (int i = 0; i < 120; i++, at += 1_000 / 6) {
			this.estimator.admitted(at);
		}
		long slow = DOORS + 20_000;
		for (int i = 0; i < 20; i++) {
			this.estimator.admitted(slow + i * 500L);
		}
		WaitEstimate estimate = this.estimator.estimate(DOORS + 30_000, 10);
		assertThat(estimate.basis()).isEqualTo(Basis.MEASURED);
		assertThat(estimate.ratePerSec()).isCloseTo(2.0, within(1e-9));
		assertThat(estimate.estimateMs()).isEqualTo(5_000);
	}

	/** A rate of 0: nobody admitted in the window. No estimate, and the basis says so. */
	@Test
	void aRateOfZeroGivesNoEstimate() {
		this.estimator.admitted(DOORS);
		this.estimator.admitted(DOORS + 500);
		WaitEstimate stillMoving = this.estimator.estimate(DOORS + 10_000, 7);
		assertThat(stillMoving.basis()).isEqualTo(Basis.MEASURED);
		WaitEstimate stopped = this.estimator.estimate(DOORS + 10_501, 7);
		assertThat(stopped.basis()).isEqualTo(Basis.NONE);
		assertThat(stopped.estimateMs()).isNull();
		assertThat(stopped.ratePerSec()).isZero();
		// First in line, with the queue stopped: still no estimate.
		assertThat(this.estimator.estimate(DOORS + 10_501, 0).estimateMs()).isNull();
	}

	@Test
	void theFirstInLineWaitsNothing() {
		assertThat(this.estimator.estimate(DOORS, 0).estimateMs()).isZero();
	}

}
