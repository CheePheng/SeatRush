package dev.seatrush.engine.show;

import java.sql.Types;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.jspecify.annotations.Nullable;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The {@code shows}, {@code buyers} and {@code show_results} rows of a show (ARCHITECTURE.md Section
 * 7). The live queue is in the engine's memory; these rows are its record, which the end-of-show
 * check reads back (6.6) instead of trusting the code that wrote them.
 *
 * <p>Every write here is a short transaction of its own (each statement, or each batch, on its own
 * connection in auto-commit). The admission's write in particular takes the buyer's row lock
 * ({@code FOR UPDATE}, since {@code admission_seq} is a column of a full unique constraint), so it
 * must not wait for a seat's lock or a payment's while it keeps it (6.3): it changes one buyer row
 * and nothing else, and the buyer it admits has not held a seat or paid yet, so nothing of theirs
 * holds a lock on that row. The show makes sure of that: a buyer's holds and payments wait until
 * this write has committed (a bot's thread before it starts, the visitor's request in
 * {@code LiveShow.awaitAdmissionWritten}, since M4's review).
 */
@Repository
public class ShowStore {

	static final String INSERT_SHOW = """
			INSERT INTO shows (id, seed, settings_version, doors_open_at_ms)
			VALUES (:id, :seed, :settingsVersion, :doorsOpenAtMs)""";

	static final String INSERT_SHOW_WITH_VISITOR = """
			INSERT INTO shows (id, seed, settings_version, doors_open_at_ms, visitor_buyer_id, visitor_hash)
			VALUES (:id, :seed, :settingsVersion, :doorsOpenAtMs, :visitorBuyerId, :visitorHash)""";

	static final String INSERT_BUYER = """
			INSERT INTO buyers (id, show_id, kind, arrived_at_ms)
			VALUES (:id, :showId, :kind, :arrivedAtMs)""";

	/** A buyer who joins the queue: their place and first estimate come with the row (6.2). */
	static final String INSERT_PLACED_BUYER = """
			INSERT INTO buyers (id, show_id, kind, arrived_at_ms, place, first_estimate_ms, estimate_basis)
			VALUES (:id, :showId, :kind, :arrivedAtMs, :place, :firstEstimateMs, :estimateBasis)""";

	/** A buyer who was in the waiting room before their row had a place: the visitor. */
	static final String PLACE_BUYER = """
			UPDATE buyers SET place = :place, first_estimate_ms = :firstEstimateMs, estimate_basis = :estimateBasis
			 WHERE show_id = :showId AND id = :id AND place IS NULL""";

	/**
	 * An admission: its sequence number, its show time, and whether the buyer's wait overlapped a
	 * fast-forward (6.2). One buyer row, in a transaction of its own (see the class comment).
	 */
	static final String ADMIT = """
			UPDATE buyers SET admission_seq = :admissionSeq, admitted_at_ms = :admittedAtMs,
			                  wait_overlapped_skip = :overlappedSkip
			 WHERE show_id = :showId AND id = :id AND admission_seq IS NULL""";

	static final String OUTCOME = "UPDATE buyers SET outcome = :outcome WHERE show_id = :showId AND id = :id";

	/** Whoever has a ticket bought one, whichever path settled their payment. */
	static final String TICKET_OUTCOMES = """
			UPDATE buyers b SET outcome = 'ticket'
			 WHERE b.show_id = :showId
			   AND EXISTS (SELECT 1 FROM tickets t WHERE t.show_id = b.show_id AND t.buyer_id = b.id)""";

	static final String SPEED = "UPDATE shows SET speed = :speed WHERE id = :id";

	static final String END_SHOW = """
			UPDATE shows SET status = 'ENDED', ended_at_ms = :endedAtMs, end_reason = :endReason, speed = 1
			 WHERE id = :id AND status = 'RUNNING'""";

	static final String INSERT_RESULT = """
			INSERT INTO show_results (show_id, result, checked_at) VALUES (:showId, CAST(:result AS jsonb), :checkedAt)""";

	static final String RESULT_OF = "SELECT result::text FROM show_results WHERE show_id = :showId";

	/** A buyer joining the queue, as stored. */
	public record PlacedRow(UUID id, BuyerKind kind, long arrivedAtMs, int place, @Nullable Long firstEstimateMs,
			String estimateBasis) {
	}

	private final JdbcClient jdbc;

	public ShowStore(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public void insertShow(UUID showId, long seed, int settingsVersion, long doorsOpenAtMs) {
		this.jdbc.sql(INSERT_SHOW)
			.param("id", showId)
			.param("seed", seed)
			.param("settingsVersion", settingsVersion)
			.param("doorsOpenAtMs", doorsOpenAtMs)
			.update();
	}

	/** A show and its visitor's row, the visitor in the waiting room from show time 0. */
	public void insertShow(UUID showId, long seed, int settingsVersion, long doorsOpenAtMs, UUID visitorId) {
		insertShow(showId, seed, settingsVersion, doorsOpenAtMs, visitorId, null);
	}

	/**
	 * A show and its visitor's row, with the visitor's salted hash ({@code X-Visitor}, M5) when the show
	 * came through the API. The hash is daily-salted (D25) and the database goes with the container
	 * (D6); it is never logged.
	 */
	public void insertShow(UUID showId, long seed, int settingsVersion, long doorsOpenAtMs, UUID visitorId,
			@Nullable String visitorHash) {
		this.jdbc.sql(INSERT_SHOW_WITH_VISITOR)
			.param("id", showId)
			.param("seed", seed)
			.param("settingsVersion", settingsVersion)
			.param("doorsOpenAtMs", doorsOpenAtMs)
			.param("visitorBuyerId", visitorId)
			.param("visitorHash", visitorHash, Types.VARCHAR)
			.update();
		insertBuyers(showId, BuyerKind.VISITOR, 0, List.of(visitorId));
	}

	/** Inserts the buyers in one batch, all of one kind and arriving at one show time. */
	public void insertBuyers(UUID showId, BuyerKind kind, long arrivedAtMs, Collection<UUID> buyerIds) {
		if (buyerIds.isEmpty()) {
			return;
		}
		JdbcClient.BatchSpec batch = this.jdbc.sql(INSERT_BUYER).batch();
		for (UUID buyerId : buyerIds) {
			batch = batch.entry((entry) -> entry.param("id", buyerId)
				.param("showId", showId)
				.param("kind", kind.name())
				.param("arrivedAtMs", arrivedAtMs));
		}
		batch.update();
	}

	/** Inserts buyers who join the queue, with their places and first estimates, in one batch. */
	public void insertPlaced(UUID showId, Collection<PlacedRow> rows) {
		if (rows.isEmpty()) {
			return;
		}
		JdbcClient.BatchSpec batch = this.jdbc.sql(INSERT_PLACED_BUYER).batch();
		for (PlacedRow row : rows) {
			batch = batch.entry((entry) -> entry.param("id", row.id())
				.param("showId", showId)
				.param("kind", row.kind().name())
				.param("arrivedAtMs", row.arrivedAtMs())
				.param("place", row.place())
				.param("firstEstimateMs", row.firstEstimateMs(), Types.BIGINT)
				.param("estimateBasis", row.estimateBasis()));
		}
		batch.update();
	}

	/** Gives a buyer who already has a row (the visitor) a place and a first estimate. */
	public void place(UUID showId, UUID buyerId, int place, @Nullable Long firstEstimateMs, String estimateBasis) {
		int updated = this.jdbc.sql(PLACE_BUYER)
			.param("place", place)
			.param("firstEstimateMs", firstEstimateMs, Types.BIGINT)
			.param("estimateBasis", estimateBasis)
			.param("showId", showId)
			.param("id", buyerId)
			.update();
		if (updated != 1) {
			throw new IllegalStateException("Buyer " + buyerId + " of show " + showId + " had a place already");
		}
	}

	/** Records an admission (see {@link #ADMIT}). */
	public void admit(UUID showId, UUID buyerId, int admissionSeq, long admittedAtMs, boolean overlappedSkip) {
		int updated = this.jdbc.sql(ADMIT)
			.param("admissionSeq", admissionSeq)
			.param("admittedAtMs", admittedAtMs)
			.param("overlappedSkip", overlappedSkip)
			.param("showId", showId)
			.param("id", buyerId)
			.update();
		if (updated != 1) {
			throw new IllegalStateException("Buyer " + buyerId + " of show " + showId + " was admitted already");
		}
	}

	/** Records each buyer's outcome, then {@code ticket} for every buyer with a ticket. */
	public void outcomes(UUID showId, Map<UUID, BuyerOutcome> outcomes) {
		if (!outcomes.isEmpty()) {
			JdbcClient.BatchSpec batch = this.jdbc.sql(OUTCOME).batch();
			for (Map.Entry<UUID, BuyerOutcome> outcome : outcomes.entrySet()) {
				batch = batch.entry((entry) -> entry.param("outcome", outcome.getValue().dbName())
					.param("showId", showId)
					.param("id", outcome.getKey()));
			}
			batch.update();
		}
		this.jdbc.sql(TICKET_OUTCOMES).param("showId", showId).update();
	}

	public void speed(UUID showId, int speed) {
		this.jdbc.sql(SPEED).param("speed", speed).param("id", showId).update();
	}

	/** Marks the show ended, once. */
	public boolean end(UUID showId, long endedAtMs, String endReason) {
		return this.jdbc.sql(END_SHOW)
			.param("endedAtMs", endedAtMs)
			.param("endReason", endReason)
			.param("id", showId)
			.update() == 1;
	}

	public void insertResult(UUID showId, String resultJson, long checkedAtWallMs) {
		this.jdbc.sql(INSERT_RESULT)
			.param("showId", showId)
			.param("result", resultJson)
			.param("checkedAt", checkedAtWallMs)
			.update();
	}

	/** The show's stored result, as JSON. */
	public Optional<String> result(UUID showId) {
		return this.jdbc.sql(RESULT_OF).param("showId", showId).query(String.class).optional();
	}

}
