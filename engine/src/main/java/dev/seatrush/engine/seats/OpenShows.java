package dev.seatrush.engine.seats;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.stereotype.Component;

/**
 * The shows this engine has opened, by id. The payment paths that do not start from a buyer's
 * request, the bank's callbacks and the reconciler, find a show's seats, clock and stream here
 * (ARCHITECTURE.md 6.4). {@link SeatService#open} adds each show.
 *
 * <p>The reconciler serves only these shows. In the engine that is every show in the database,
 * since each wake starts with an empty one; in the tests, several Spring contexts share one
 * database, and each must settle only its own shows' payments. M4's show lifecycle decides when a
 * show leaves (not before its payments have settled).
 */
@Component
public class OpenShows {

	private final ConcurrentMap<UUID, ShowSeats> shows = new ConcurrentHashMap<>();

	void add(ShowSeats show) {
		this.shows.put(show.showId(), show);
	}

	/** The show's seats, if this engine opened it. */
	public Optional<ShowSeats> find(UUID showId) {
		return Optional.ofNullable(this.shows.get(showId));
	}

	/** The ids of the shows this engine has opened. */
	public List<UUID> ids() {
		return List.copyOf(this.shows.keySet());
	}

}
