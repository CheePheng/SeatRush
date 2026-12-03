package dev.seatrush.engine.show;

import java.util.Collection;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The {@code shows} and {@code buyers} rows of a show. M2 needs only enough of them for seats and
 * tickets to refer to; the show's lifecycle (status, speed, end) and the queue columns are written
 * from M4.
 */
@Repository
public class ShowStore {

	static final String INSERT_SHOW = """
			INSERT INTO shows (id, seed, settings_version, doors_open_at_ms)
			VALUES (:id, :seed, :settingsVersion, :doorsOpenAtMs)""";

	static final String INSERT_BUYER = """
			INSERT INTO buyers (id, show_id, kind, arrived_at_ms)
			VALUES (:id, :showId, :kind, :arrivedAtMs)""";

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

}
