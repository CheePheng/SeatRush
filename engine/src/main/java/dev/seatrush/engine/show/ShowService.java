package dev.seatrush.engine.show;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.SeatSettings;
import dev.seatrush.engine.seats.ShowSeats;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;

/**
 * Creates and runs shows (ARCHITECTURE.md 6.1): one {@link LiveShow} each, with its own clock,
 * queue, bots and sweeper. M4 drives them in-process; M5 puts the HTTP API and the show limits
 * (two at once, one per visitor, quiet, away) in front of them.
 *
 * <p>Creating a show writes its {@code shows} row and the visitor's {@code buyers} row, starts its
 * clock (show time 0), inserts its seats, and starts it: the doors open 3 s later. The bots' rows are
 * written as they join the queue: the 360 in the waiting room when the doors open, the others as
 * they arrive.
 */
@Service
public class ShowService implements DisposableBean {

	private final SeatService seats;

	private final ShowStore store;

	private final ShowSettings settings;

	private final LiveShow.Services services;

	private final ConcurrentMap<UUID, LiveShow> shows = new ConcurrentHashMap<>();

	public ShowService(SeatService seats, PaymentService payments, ShowStore store, ShowCheck check, OpenShows openShows,
			ShowSettings settings, JsonMapper json, Clock clock) {
		this.seats = seats;
		this.store = store;
		this.settings = settings;
		this.services = new LiveShow.Services(seats, payments, store, check, openShows, json, clock);
	}

	/** A show with the engine's settings, on real time. */
	public LiveShow create(long seed) {
		return create(seed, this.settings, WallClock.system());
	}

	/**
	 * A show with the given settings, on the given wall clock (tests use smaller shows, and clocks
	 * they move by hand).
	 */
	public LiveShow create(long seed, ShowSettings settings, WallClock wall) {
		UUID showId = UUID.randomUUID();
		UUID visitorId = UUID.randomUUID();
		List<UUID> botIds = new ArrayList<>(settings.bots().count());
		for (int i = 0; i < settings.bots().count(); i++) {
			botIds.add(UUID.randomUUID());
		}
		this.store.insertShow(showId, seed, settings.settingsVersion(), settings.queue().doorsOpenAtMs(), visitorId);
		long createdWallNanos = wall.nanos();
		ShowClock clock = new ShowClock(wall);
		ShowSeats showSeats = this.seats.open(showId, Hall.from(settings), clock, SeatSettings.from(settings));
		LiveShow show = new LiveShow(showId, seed, visitorId, botIds, settings, clock, showSeats, createdWallNanos,
				this.services);
		this.shows.put(showId, show);
		show.result().whenComplete((result, failure) -> this.shows.remove(showId));
		show.start();
		return show;
	}

	/** A running show. */
	public Optional<LiveShow> find(UUID showId) {
		return Optional.ofNullable(this.shows.get(showId));
	}

	/** The shows running now. */
	public List<LiveShow> running() {
		return List.copyOf(this.shows.values());
	}

	/** The engine stops: every running show stops at once (its database goes with the container, D6). */
	@Override
	public void destroy() {
		for (LiveShow show : this.shows.values()) {
			show.abandon();
		}
	}

}
