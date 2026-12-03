package dev.seatrush.engine.show;

import java.util.Map;
import java.util.UUID;

import dev.seatrush.engine.testdb.WithTestDatabase;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The end-of-show check's queue numbers come from the rows, not from the gate's own count
 * (ARCHITECTURE.md 6.6), and can be non-zero: buyer rows planted past the queue's code, one admitted
 * after a later place, one passed over and never admitted (added in M4, after a mutation run), and
 * waits whose estimates were off by known amounts, some of them fast-forwarded.
 */
@WithTestDatabase
@SpringBootTest
class ShowCheckTests {

	static final long DOORS = 3_000;

	@Autowired
	private ShowStore shows;

	@Autowired
	private ShowCheck check;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aBuyerAdmittedAfterSomeoneWithALaterPlaceIsCountedOutOfOrder() {
		UUID show = show();
		// Places 1, 2, 3, 4, admitted in the order 1, 3, 2, 4: place 2 came after place 3.
		buyer(show, 1, 1, 0L, 3_000L, false);
		buyer(show, 2, 3, 1_000L, 3_500L, false);
		buyer(show, 3, 2, 2_000L, 3_400L, false);
		buyer(show, 4, 4, 3_000L, 3_600L, false);
		ShowCheck.QueueOrder order = this.check.queueOrder(show, 4);
		System.out.println("checker-must-fail, queue: places admitted in the order 1, 3, 2, 4: " + order
				+ ", outOfOrderAdmissions=" + order.outOfOrder());
		assertThat(order).isEqualTo(new ShowCheck.QueueOrder(1, 0));

		UUID inOrder = show();
		for (int place = 1; place <= 4; place++) {
			buyer(inOrder, place, place, 0L, 3_000L + place * 100L, false);
		}
		assertThat(this.check.queueOrder(inOrder, 4)).isEqualTo(new ShowCheck.QueueOrder(0, 0));
	}

	/**
	 * The gate of the mutation run: the second buyer in the queue went in before the head, again and
	 * again, so place 1 waited to the end and was never admitted, while every admission was in order.
	 */
	@Test
	void aBuyerPassedOverAndNeverAdmittedIsCountedOutOfOrder() {
		UUID show = show();
		buyer(show, 1, null, 0L, null, false);
		buyer(show, 2, 1, 0L, 3_000L, false);
		buyer(show, 3, 2, 0L, 3_100L, false);
		buyer(show, 4, 3, 0L, 3_200L, false);
		ShowCheck.QueueOrder order = this.check.queueOrder(show, 3);
		System.out.println("checker-must-fail, queue: place 1 never admitted, places 2, 3, 4 admitted: " + order
				+ ", outOfOrderAdmissions=" + order.outOfOrder());
		assertThat(order).isEqualTo(new ShowCheck.QueueOrder(0, 1));
	}

	/**
	 * The bots stop at 3:00 after two admissions; the bots behind those leave the queue unadmitted,
	 * and the visitor, behind them, is admitted afterwards: nobody was passed over.
	 */
	@Test
	void buyersWhoLeftWhenTheBotsStoppedAreNotPassedOverByTheVisitorAdmittedAfter() {
		UUID show = show();
		buyer(show, 1, 1, 0L, 3_000L, false);
		buyer(show, 2, 2, 0L, 3_100L, false);
		buyer(show, 3, null, 0L, null, false);
		buyer(show, 4, null, 0L, null, false);
		buyer(show, 5, 3, 0L, 190_000L, false);
		assertThat(this.check.queueOrder(show, 2)).isEqualTo(new ShowCheck.QueueOrder(0, 0));
		// Had the visitor been admitted before the bots stopped, the two would have been passed over.
		assertThat(this.check.queueOrder(show, 3)).isEqualTo(new ShowCheck.QueueOrder(0, 2));
	}

	/**
	 * Real waits run from the later of arrival and the doors (6.2). Here: errors of 100, 200, 300, 400
	 * and 500 ms for waits that did not overlap a fast-forward; 1,000 and 3,000 ms for two that did;
	 * one buyer never admitted is left out. Two buyers never got an estimate (they joined with the rate
	 * at 0): one admitted, one never admitted, and {@code noEstimate} counts both (since M4's review,
	 * which found that it counted admitted buyers only).
	 */
	@Test
	void theEstimateErrorsComeFromTheWaitLogWithFastForwardedWaitsApart() {
		UUID show = show();
		// Arrived before the doors: the wait counts from the doors (3,000).
		buyer(show, 1, 1, 0L, 5_000L, false, 2_100L);
		buyer(show, 2, 2, 0L, 6_000L, false, 3_200L);
		// Arrived after the doors: the wait counts from the arrival.
		buyer(show, 3, 3, 4_000L, 9_000L, false, 4_700L);
		buyer(show, 4, 4, 4_000L, 9_000L, false, 4_600L);
		buyer(show, 5, 5, 4_000L, 9_000L, false, 5_500L);
		buyer(show, 6, 6, 4_000L, 9_000L, true, 6_000L);
		buyer(show, 7, 7, 4_000L, 9_000L, true, 8_000L);
		buyer(show, 8, 8, 4_000L, 9_000L, false, null);
		buyer(show, 9, null, 5_000L, null, false, 1_000L);
		buyer(show, 10, null, 5_000L, null, false, null);
		Map<Boolean, ShowCheck.Errors> errors = this.check.estimateErrors(show);
		long noEstimate = this.check.noEstimate(show);
		System.out.println("checker-must-fail, estimates: " + errors + ", noEstimate=" + noEstimate);
		assertThat(errors.get(false)).isEqualTo(new ShowCheck.Errors(5, 300L, 500L));
		assertThat(errors.get(true)).isEqualTo(new ShowCheck.Errors(2, 1_000L, 3_000L));
		assertThat(noEstimate).isEqualTo(2);
	}

	private UUID show() {
		UUID show = UUID.randomUUID();
		this.shows.insertShow(show, 1, 1, DOORS);
		return show;
	}

	private void buyer(UUID show, int place, @Nullable Integer admission, long arrivedAtMs, @Nullable Long admittedAtMs,
			boolean fastForwarded) {
		buyer(show, place, admission, arrivedAtMs, admittedAtMs, fastForwarded, 0L);
	}

	private void buyer(UUID show, int place, @Nullable Integer admission, long arrivedAtMs, @Nullable Long admittedAtMs,
			boolean fastForwarded, @Nullable Long estimateMs) {
		this.jdbc.sql("""
				INSERT INTO buyers (id, show_id, kind, arrived_at_ms, place, admission_seq, admitted_at_ms,
				                    first_estimate_ms, estimate_basis, wait_overlapped_skip)
				VALUES (:id, :showId, 'BOT', :arrivedAtMs, :place, :admission, :admittedAtMs, :estimateMs, :basis,
				        :fastForwarded)""")
			.param("id", UUID.randomUUID())
			.param("showId", show)
			.param("arrivedAtMs", arrivedAtMs)
			.param("place", place)
			.param("admission", admission, java.sql.Types.INTEGER)
			.param("admittedAtMs", admittedAtMs, java.sql.Types.BIGINT)
			.param("estimateMs", estimateMs, java.sql.Types.BIGINT)
			.param("basis", (estimateMs != null) ? "measured" : "none")
			.param("fastForwarded", fastForwarded)
			.update();
	}

}
