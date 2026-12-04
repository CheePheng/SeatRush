package dev.seatrush.engine.show;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.SeatSettings;
import dev.seatrush.engine.seats.ShowSeats;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Creates and runs shows (ARCHITECTURE.md 6.1): one {@link LiveShow} each, with its own clock,
 * queue, bots and sweeper. M4 drove them in-process; since M5 the HTTP API creates them through
 * {@link #createFor}, which applies the show limits: at most {@code limits.showsAtOnce} (2) whose sale
 * is on, and one per visitor, a new show ending the visitor's running one ({@code replaced}, D15).
 *
 * <p>Creating a show writes its {@code shows} row and the visitor's {@code buyers} row, starts its
 * clock (show time 0), inserts its seats, and starts it: the doors open 3 s later. The bots' rows are
 * written as they join the queue: the 360 in the waiting room when the doors open, the others as
 * they arrive.
 *
 * <p>Once a show has ended, the engine keeps an {@link EndedShow} of it until the container sleeps,
 * so its page can still read the result and its actions answer {@code show_ended}. The engine report
 * ({@link #report}) says which shows run, which ended in the last 10 minutes and when, and how long the
 * engine has been idle (D23).
 */
@Service
public class ShowService implements DisposableBean {

	/** The show cap is reached (D15): {@code 503 server_full}. */
	public static final class ServerFull extends RuntimeException {

		private final int running;

		private final int max;

		ServerFull(int running, int max) {
			super(running + " shows running, at most " + max);
			this.running = running;
			this.max = max;
		}

		public int running() {
			return this.running;
		}

		public int max() {
			return this.max;
		}

	}

	/** A running show, as the engine report lists it (Section 9). */
	public record RunningShow(UUID showId, @Nullable String visitor, long runningForMs) {
	}

	/**
	 * A show that has ended, as the engine report lists it for {@link #ENDED_SHOWS_LISTED_FOR} (Section 9;
	 * added after M6's review): how long it ran, from its creation to its end, and how long ago it ended.
	 */
	public record ShowEnd(UUID showId, @Nullable String visitor, long ranForMs, long endedForMs) {
	}

	/** Counts since the engine started, for the engine report's {@code stats}. */
	public record Stats(long uptimeMs, long showsStarted, long showsEnded, long buyers, long secondTicketsRefused,
			long seatRequests, @Nullable Long seatRequestP95Ms) {
	}

	/** The engine report's show part (Section 9, D23). */
	public record Report(int runningShows, long idleForMs, boolean showRanSinceStart, List<RunningShow> shows,
			List<ShowEnd> endedShows, Stats stats) {
	}

	/**
	 * How long the engine report lists a show after its end. The Durable Object counts each visitor's show time
	 * from the report (D25), and without the end's time it could only end a show at the first report that no
	 * longer listed it, up to its alarm's minute late (M6's review). Ten minutes is longer than it goes without
	 * a report while the engine runs: its alarm reads one every minute, and three failures in a row stop the
	 * engine.
	 */
	static final Duration ENDED_SHOWS_LISTED_FOR = Duration.ofMinutes(10);

	/** A show's end, kept for the report: the end on the service's wall clock. */
	private record EndedAt(UUID showId, @Nullable String visitor, long ranForMs, long endedWallNanos) {
	}

	private final SeatService seats;

	private final ShowStore store;

	private final ShowSettings settings;

	private final LiveShow.Services services;

	/** The wall clock of the shows the API creates: the system's, or a clock a test moves by hand. */
	private final WallClock wall;

	private final ConcurrentMap<UUID, LiveShow> shows = new ConcurrentHashMap<>();

	private final ConcurrentMap<UUID, EndedShow> ended = new ConcurrentHashMap<>();

	/** The visitor (their salted hash, {@code X-Visitor}) of each running show the API created. */
	private final ConcurrentMap<UUID, String> visitors = new ConcurrentHashMap<>();

	/** The shows ended in the last {@link #ENDED_SHOWS_LISTED_FOR}, for the engine report. */
	private final ConcurrentMap<UUID, EndedAt> recentEnds = new ConcurrentHashMap<>();

	/** Creations one at a time: the cap and the one-show-per-visitor rule are checked with nothing in between. */
	private final ReentrantLock creating = new ReentrantLock();

	private final long startedWallNanos;

	private volatile long lastEndedWallNanos = -1;

	private final AtomicLong showsStarted = new AtomicLong();

	private final AtomicLong showsEnded = new AtomicLong();

	private final AtomicLong endedBuyers = new AtomicLong();

	private final AtomicLong endedSecondTickets = new AtomicLong();

	/** As the tests of M4 made it: the API's shows on the system's wall clock. */
	public ShowService(SeatService seats, PaymentService payments, ShowStore store, ShowCheck check, OpenShows openShows,
			ShowSettings settings, JsonMapper json, Clock clock) {
		this(seats, payments, store, check, openShows, settings, json, clock, WallClock.system(),
				new SeatRequestTimes());
	}

	@Autowired
	public ShowService(SeatService seats, PaymentService payments, ShowStore store, ShowCheck check, OpenShows openShows,
			ShowSettings settings, JsonMapper json, Clock clock, WallClock wall, SeatRequestTimes seatRequestTimes) {
		this.seats = seats;
		this.store = store;
		this.settings = settings;
		this.wall = wall;
		this.services = new LiveShow.Services(seats, payments, store, check, openShows, json, clock, seatRequestTimes);
		this.startedWallNanos = wall.nanos();
	}

	/** A show with the engine's settings, on real time, driven in-process. */
	public LiveShow create(long seed) {
		return create(seed, this.settings, WallClock.system());
	}

	/**
	 * A show with the given settings, on the given wall clock, driven in-process (tests use smaller
	 * shows, and clocks they move by hand). It has no page, so it does not end when no poll comes.
	 */
	public LiveShow create(long seed, ShowSettings settings, WallClock wall) {
		return start(seed, settings, wall, null, false, false);
	}

	/**
	 * A show for a visitor of the API ({@code POST /shows}, 6.1, D15): the engine's settings, a random
	 * seed, and the show ends when the visitor's page goes quiet. If the visitor has a show whose sale is
	 * on, that show ends ({@code replaced}) and this one takes its slot; otherwise the show cap applies.
	 * @param visitor the visitor's salted hash ({@code X-Visitor})
	 * @throws ServerFull if other shows already take every slot; the visitor's own show is left running
	 */
	public LiveShow createFor(String visitor) {
		this.creating.lock();
		try {
			LiveShow own = null;
			int others = 0;
			for (LiveShow show : this.shows.values()) {
				if (!show.saleOn()) {
					continue;
				}
				if (visitor.equals(this.visitors.get(show.id()))) {
					own = show;
				}
				else {
					others++;
				}
			}
			int max = this.settings.limits().showsAtOnce();
			if (others >= max) {
				throw new ServerFull(others, max);
			}
			if (own != null) {
				own.endEarly(LiveShow.REPLACED);
			}
			return start(newSeed(), this.settings, this.wall, visitor, false, true);
		}
		finally {
			this.creating.unlock();
		}
	}

	/**
	 * A crowd show (load-test profile only, Section 12): the engine's settings with {@code seats} seats
	 * in rows of the usual length and no bots; its buyers join through the API one by one. It takes a
	 * slot like any show, and ends when its buyers stop polling, as a visitor's show does.
	 * @param seats a whole number of rows of {@code hall.seatsPerRow} seats, at most 26 rows
	 * @throws IllegalArgumentException if the seats do not make such a hall
	 * @throws ServerFull if every slot is taken
	 */
	public LiveShow createCrowd(int seats) {
		int perRow = this.settings.hall().seatsPerRow();
		if (seats < perRow || seats % perRow != 0 || seats / perRow > 26) {
			throw new IllegalArgumentException("A crowd show has whole rows of " + perRow + " seats, 1 to 26 rows");
		}
		ShowSettings.Bots bots = this.settings.bots();
		ShowSettings crowd = new ShowSettings(this.settings.settingsVersion(),
				new ShowSettings.HallSize(seats / perRow, perRow), this.settings.priceCoins(), this.settings.queue(),
				this.settings.timers(),
				new ShowSettings.Bots(0, 0, bots.arrivalsOverMs(), bots.thinkMinMs(), bots.thinkMaxMs(),
						bots.maxAttempts(), bots.stagedPaymentsPer100(), bots.retryMinMs(), bots.retryMaxMs(),
						bots.snapshotEveryMs(), bots.stopAfterWallMs()),
				this.settings.payments(), this.settings.bank(), this.settings.limits());
		this.creating.lock();
		try {
			int running = (int) this.shows.values().stream().filter(LiveShow::saleOn).count();
			int max = this.settings.limits().showsAtOnce();
			if (running >= max) {
				throw new ServerFull(running, max);
			}
			return start(newSeed(), crowd, this.wall, null, true, true);
		}
		finally {
			this.creating.unlock();
		}
	}

	private LiveShow start(long seed, ShowSettings settings, WallClock wall, @Nullable String visitor, boolean crowd,
			boolean watchPolls) {
		UUID showId = UUID.randomUUID();
		UUID visitorId = crowd ? null : UUID.randomUUID();
		List<UUID> botIds = new ArrayList<>(settings.bots().count());
		for (int i = 0; i < settings.bots().count(); i++) {
			botIds.add(UUID.randomUUID());
		}
		if (visitorId != null) {
			this.store.insertShow(showId, seed, settings.settingsVersion(), settings.queue().doorsOpenAtMs(), visitorId,
					visitor);
		}
		else {
			this.store.insertShow(showId, seed, settings.settingsVersion(), settings.queue().doorsOpenAtMs());
		}
		long createdWallNanos = wall.nanos();
		ShowClock clock = new ShowClock(wall);
		ShowSeats showSeats = this.seats.open(showId, Hall.from(settings), clock, SeatSettings.from(settings));
		LiveShow show = new LiveShow(showId, seed, visitorId, botIds, settings, clock, showSeats, createdWallNanos,
				this.services);
		if (watchPolls) {
			show.watchPolls();
		}
		this.shows.put(showId, show);
		if (visitor != null) {
			this.visitors.put(showId, visitor);
		}
		this.showsStarted.incrementAndGet();
		show.result().whenComplete((result, failure) -> ended(show, (failure == null) ? result : null));
		show.start();
		return show;
	}

	/** A show has ended (or failed its check): keep what its page needs, then free its slot. */
	private void ended(LiveShow show, @Nullable ShowResult result) {
		EndedShow record = show.ended(result);
		// Before the running show is removed, so a request always finds one or the other.
		this.ended.put(show.id(), record);
		this.showsEnded.incrementAndGet();
		this.endedBuyers.addAndGet(show.buyersPlaced());
		this.endedSecondTickets.addAndGet(record.counters().secondTicketsRefused());
		long now = this.wall.nanos();
		this.lastEndedWallNanos = now;
		long ranForMs = TimeUnit.NANOSECONDS.toMillis(show.clock().wall().nanos() - show.createdWallNanos());
		forgetOldEnds(now);
		this.recentEnds.put(show.id(), new EndedAt(show.id(), this.visitors.get(show.id()), ranForMs, now));
		this.visitors.remove(show.id());
		this.shows.remove(show.id());
	}

	private void forgetOldEnds(long now) {
		long listedFor = ENDED_SHOWS_LISTED_FOR.toNanos();
		this.recentEnds.values().removeIf((end) -> now - end.endedWallNanos() >= listedFor);
	}

	private static long newSeed() {
		return ThreadLocalRandom.current().nextLong(1, 1_000_000);
	}

	/** A running show (its end-of-show check not done yet). */
	public Optional<LiveShow> find(UUID showId) {
		return Optional.ofNullable(this.shows.get(showId));
	}

	/** A show that has ended, as the engine keeps it. */
	public Optional<EndedShow> findEnded(UUID showId) {
		return Optional.ofNullable(this.ended.get(showId));
	}

	/** The shows running now. */
	public List<LiveShow> running() {
		return List.copyOf(this.shows.values());
	}

	/**
	 * The engine report's show part (Section 9): the shows running (until their end-of-show check is
	 * done, so idleness counts the end's work too), the shows that ended in the last
	 * {@link #ENDED_SHOWS_LISTED_FOR} with when (a show that ends while the report is made can be in both
	 * lists: it has ended), how long since the last one ended (or since the start if none has run; 0 while
	 * one runs), and counts since the start.
	 */
	public Report report() {
		long now = this.wall.nanos();
		List<RunningShow> running = new ArrayList<>();
		long buyers = this.endedBuyers.get();
		long secondTickets = this.endedSecondTickets.get();
		for (Map.Entry<UUID, LiveShow> entry : this.shows.entrySet()) {
			LiveShow show = entry.getValue();
			running.add(new RunningShow(entry.getKey(), this.visitors.get(entry.getKey()),
					TimeUnit.NANOSECONDS.toMillis(show.clock().wall().nanos() - show.createdWallNanos())));
			buyers += show.buyersPlaced();
			secondTickets += show.counters().secondTicketsRefused();
		}
		forgetOldEnds(now);
		List<ShowEnd> ends = new ArrayList<>();
		for (EndedAt end : this.recentEnds.values()) {
			ends.add(new ShowEnd(end.showId(), end.visitor(), end.ranForMs(),
					TimeUnit.NANOSECONDS.toMillis(Math.max(0, now - end.endedWallNanos()))));
		}
		long lastEnded = this.lastEndedWallNanos;
		long idleSince = (lastEnded >= 0) ? lastEnded : this.startedWallNanos;
		long idleForMs = running.isEmpty() ? TimeUnit.NANOSECONDS.toMillis(now - idleSince) : 0;
		SeatRequestTimes times = this.services.seatRequestTimes();
		Stats stats = new Stats(TimeUnit.NANOSECONDS.toMillis(now - this.startedWallNanos), this.showsStarted.get(),
				this.showsEnded.get(), buyers, secondTickets, times.count(), times.p95Ms());
		return new Report(running.size(), idleForMs, this.showsStarted.get() > 0, List.copyOf(running),
				List.copyOf(ends), stats);
	}

	/** The engine stops: every running show stops at once (its database goes with the container, D6). */
	@Override
	public void destroy() {
		for (LiveShow show : this.shows.values()) {
			show.abandon();
		}
	}

}
