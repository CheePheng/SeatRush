package dev.seatrush.engine.show;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import dev.seatrush.engine.payments.MoneyCheck;
import dev.seatrush.engine.payments.MoneyCheckResult;
import dev.seatrush.engine.seats.SeatCheck;
import dev.seatrush.engine.seats.SeatCheckResult;
import dev.seatrush.engine.seats.ShowSeats;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The end-of-show check (ARCHITECTURE.md 6.6): the seat part ({@link SeatCheck}), the money part
 * ({@link MoneyCheck}), out-of-order admissions recomputed in SQL from {@code place} and
 * {@code admission_seq} (apart from the gate's own code), and the estimate errors from the wait log
 * in {@code buyers}, with waits that overlapped a fast-forward apart. It builds the {@code result} of
 * Section 5.
 *
 * <p>{@code outOfOrderAdmissions} has two parts. The design's statement counts buyers admitted after
 * someone with a later place. Added in M4, after a mutation run in which a gate that let the second
 * buyer in the queue in before the head, again and again, passed a whole show with 0: it cannot see
 * a buyer who is passed over and never admitted, since only admitted buyers have a sequence number.
 * So it also counts buyers never admitted whose place is earlier than that of a buyer admitted while
 * they still waited.
 */
@Component
public class ShowCheck {

	/** Buyers admitted after someone with a later place (6.6, as designed). */
	static final String OUT_OF_ORDER_ADMISSIONS = """
			SELECT count(*) FROM (
			  SELECT place,
			         max(place) OVER (ORDER BY admission_seq
			                          ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING) AS max_before
			    FROM buyers
			   WHERE show_id = :showId AND admission_seq IS NOT NULL) t
			 WHERE place < max_before""";

	/**
	 * The estimate errors (6.2): for each admitted buyer, the first estimate against the real wait
	 * (admitted minus the later of arrival and doors open, in show time), waits that overlapped a
	 * fast-forward apart. {@code percentile_disc} skips buyers without an estimate, whom
	 * {@link #NO_ESTIMATE} counts.
	 */
	static final String ESTIMATE_ERRORS = """
			WITH waits AS (
			  SELECT b.first_estimate_ms AS estimate_ms,
			         b.admitted_at_ms - greatest(b.arrived_at_ms, s.doors_open_at_ms) AS actual_ms,
			         b.wait_overlapped_skip AS fast_forwarded
			    FROM buyers b JOIN shows s ON s.id = b.show_id
			   WHERE b.show_id = :showId AND b.admitted_at_ms IS NOT NULL
			)
			SELECT fast_forwarded,
			       count(estimate_ms) AS buyers,
			       percentile_disc(0.5) WITHIN GROUP (ORDER BY abs(estimate_ms - actual_ms)) AS median_abs_ms,
			       percentile_disc(0.9) WITHIN GROUP (ORDER BY abs(estimate_ms - actual_ms)) AS p90_abs_ms
			  FROM waits
			 GROUP BY fast_forwarded""";

	/**
	 * {@code noEstimate} (6.2): the buyers who never got an estimate, that is, every buyer who joined
	 * the queue (a place) without a first estimate, admitted or not: the rate was 0 when they joined,
	 * and their row says {@code estimate_basis = 'none'}. Changed after M4's review: it counted admitted
	 * buyers only, so a show whose gate stopped while buyers were told "Can't estimate right now", most
	 * of them never admitted, reported 0.
	 */
	static final String NO_ESTIMATE = """
			SELECT count(*) FROM buyers
			 WHERE show_id = :showId AND place IS NOT NULL AND first_estimate_ms IS NULL""";

	/**
	 * Buyers passed over: never admitted, though a buyer with a later place was admitted while they
	 * still waited. A buyer leaves the queue without an admission only when the bots stop or the show
	 * ends, so they waited through every admission up to then, the first {@code :admittedBeforeStop}
	 * (the visitor, alone in the queue after the bots stop at 3:00, may be admitted later). In a fair
	 * queue the buyers admitted by then hold places 1 to n, and everyone never admitted comes after.
	 */
	static final String PASSED_OVER = """
			SELECT count(*) FROM buyers w
			 WHERE w.show_id = :showId AND w.place IS NOT NULL AND w.admission_seq IS NULL
			   AND w.place < (SELECT coalesce(max(a.place), 0) FROM buyers a
			                   WHERE a.show_id = :showId AND a.admission_seq <= :admittedBeforeStop)""";

	/** The visitor's own pair (6.2): first estimate, real wait, and whether it overlapped a fast-forward. */
	static final String VISITOR_WAIT = """
			SELECT b.first_estimate_ms AS estimate_ms,
			       b.admitted_at_ms - greatest(b.arrived_at_ms, s.doors_open_at_ms) AS actual_ms,
			       b.wait_overlapped_skip AS skipped
			  FROM buyers b JOIN shows s ON s.id = b.show_id
			 WHERE b.show_id = :showId AND b.id = :visitorId AND b.admitted_at_ms IS NOT NULL""";

	/** Payments the reconciler or a callback still has to settle. */
	static final String OPEN_PAYMENTS = """
			SELECT count(*) FROM payments WHERE show_id = :showId AND status IN ('PENDING', 'UNKNOWN', 'REFUND_DUE')""";

	/**
	 * What the check needs from the show itself.
	 * @param durationWallMs doors open to the end of the sale, wall time
	 * @param durationShowMs the same, show time
	 * @param checkComplete whether the show's payments were all settled when the check ran
	 * @param visitorId the visitor, for {@code yourWait}; null in a crowd show (M5), which has none
	 * @param admittedBeforeStop the admissions made before the bots stopped (or the show ended): every
	 * buyer never admitted waited through these
	 */
	public record Facts(UUID showId, ShowSeats seats, ShowSettings settings, String endReason, long durationWallMs,
			long durationShowMs, @Nullable UUID visitorId, boolean checkComplete, int admittedBeforeStop) {
	}

	/**
	 * The queue's order, recomputed from the rows.
	 * @param admittedAfterALaterPlace buyers admitted after someone with a later place (6.6)
	 * @param passedOver buyers never admitted though someone with a later place was, while they waited
	 */
	public record QueueOrder(long admittedAfterALaterPlace, long passedOver) {

		/** {@code outOfOrderAdmissions}. */
		public long outOfOrder() {
			return this.admittedAfterALaterPlace + this.passedOver;
		}

	}

	/**
	 * One group of estimate errors.
	 * @param buyers the admitted buyers of the group with an estimate, whose errors these are
	 */
	record Errors(long buyers, @Nullable Long medianAbsMs, @Nullable Long p90AbsMs) {

		static final Errors NONE = new Errors(0, null, null);

	}

	private static final Logger logger = LoggerFactory.getLogger(ShowCheck.class);

	private final JdbcClient jdbc;

	private final SeatCheck seatCheck;

	private final MoneyCheck moneyCheck;

	private final JsonMapper json;

	public ShowCheck(JdbcClient jdbc, SeatCheck seatCheck, MoneyCheck moneyCheck, JsonMapper json) {
		this.jdbc = jdbc;
		this.seatCheck = seatCheck;
		this.moneyCheck = moneyCheck;
		this.json = json;
	}

	/** Runs the check and builds the result; logs one line with the show id if a count is not 0. */
	public ShowResult run(Facts facts) {
		UUID showId = facts.showId();
		SeatCheckResult seats = this.seatCheck.check(facts.seats());
		MoneyCheckResult money = this.moneyCheck.check(showId);
		QueueOrder order = queueOrder(showId, facts.admittedBeforeStop());
		long outOfOrder = order.outOfOrder();
		Errors normal = Errors.NONE;
		Errors fastForwarded = Errors.NONE;
		for (Map.Entry<Boolean, Errors> group : estimateErrors(showId).entrySet()) {
			if (group.getKey()) {
				fastForwarded = group.getValue();
			}
			else {
				normal = group.getValue();
			}
		}
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("endReason", facts.endReason());
		result.put("seats", facts.seats().hall().seatCount());
		result.put("sold", seats.sold());
		result.put("durationWallMs", facts.durationWallMs());
		result.put("durationShowMs", facts.durationShowMs());
		result.put("secondTicketsRefused", seats.secondTicketsRefused());
		result.put("seatLedgerMismatches", seats.seatLedgerMismatches());
		result.put("chargedTwice", money.chargedTwice());
		result.put("chargesWithoutTicketOrRefund", money.chargesWithoutTicketOrRefund());
		result.put("ticketsWithoutOneCharge", money.ticketsWithoutOneCharge());
		result.put("refunds", money.refunds());
		result.put("triedTakenSeats", facts.seats().triedTakenSeats());
		result.put("races", facts.seats().races());
		result.put("paymentsRetried", facts.seats().paymentsRetried());
		result.put("outOfOrderAdmissions", outOfOrder);
		result.put("yourWait", visitorWait(showId, facts.visitorId()));
		Map<String, Object> errors = new LinkedHashMap<>();
		errors.put("buyers", normal.buyers());
		errors.put("medianAbsMs", normal.medianAbsMs());
		errors.put("p90AbsMs", normal.p90AbsMs());
		Map<String, Object> apart = new LinkedHashMap<>();
		apart.put("buyers", fastForwarded.buyers());
		apart.put("medianAbsMs", fastForwarded.medianAbsMs());
		apart.put("p90AbsMs", fastForwarded.p90AbsMs());
		errors.put("fastForwarded", apart);
		errors.put("noEstimate", noEstimate(showId));
		result.put("estimateError", errors);
		result.put("checkComplete", facts.checkComplete());
		if (outOfOrder != 0) {
			logger.warn("Show {}: the queue was out of order: {} buyers admitted after someone with a later place, {} "
					+ "passed over", showId, order.admittedAfterALaterPlace(), order.passedOver());
		}
		return new ShowResult(result, this.json.writeValueAsString(result));
	}

	/** Payments of the show still open, or owing a refund. */
	public long openPayments(UUID showId) {
		return Objects.requireNonNull(this.jdbc.sql(OPEN_PAYMENTS).param("showId", showId).query(Long.class).single());
	}

	/** The queue's order, recomputed in SQL from {@code place} and {@code admission_seq} (6.6). */
	public QueueOrder queueOrder(UUID showId, int admittedBeforeStop) {
		long admittedAfter = Objects
			.requireNonNull(this.jdbc.sql(OUT_OF_ORDER_ADMISSIONS).param("showId", showId).query(Long.class).single());
		long passedOver = Objects.requireNonNull(this.jdbc.sql(PASSED_OVER)
			.param("showId", showId)
			.param("admittedBeforeStop", admittedBeforeStop)
			.query(Long.class)
			.single());
		return new QueueOrder(admittedAfter, passedOver);
	}

	/** The estimate errors, by whether the wait overlapped a fast-forward. */
	Map<Boolean, Errors> estimateErrors(UUID showId) {
		Map<Boolean, Errors> groups = new LinkedHashMap<>();
		List<Map.Entry<Boolean, Errors>> rows = this.jdbc.sql(ESTIMATE_ERRORS)
			.param("showId", showId)
			.query((rs, row) -> Map.entry(rs.getBoolean("fast_forwarded"),
					new Errors(rs.getLong("buyers"), rs.getObject("median_abs_ms", Long.class),
							rs.getObject("p90_abs_ms", Long.class))))
			.list();
		rows.forEach((entry) -> groups.put(entry.getKey(), entry.getValue()));
		return groups;
	}

	/** The buyers who joined the queue without an estimate, admitted or not ({@link #NO_ESTIMATE}). */
	long noEstimate(UUID showId) {
		return Objects.requireNonNull(this.jdbc.sql(NO_ESTIMATE).param("showId", showId).query(Long.class).single());
	}

	/** The visitor's estimate and real wait, or null if they were never admitted (or there is no visitor). */
	private @Nullable Map<String, Object> visitorWait(UUID showId, @Nullable UUID visitorId) {
		if (visitorId == null) {
			return null;
		}
		return this.jdbc.sql(VISITOR_WAIT)
			.param("showId", showId)
			.param("visitorId", visitorId)
			.query((rs, row) -> {
				Map<String, Object> wait = new LinkedHashMap<>();
				wait.put("estimateMs", rs.getObject("estimate_ms", Long.class));
				wait.put("actualMs", rs.getLong("actual_ms"));
				wait.put("skipped", rs.getBoolean("skipped"));
				return wait;
			})
			.optional()
			.orElse(null);
	}

}
