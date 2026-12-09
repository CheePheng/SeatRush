package dev.seatrush.engine.show;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

import dev.seatrush.engine.bots.Bot;
import dev.seatrush.engine.bots.BotPlan;
import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.payments.PaymentRequest;
import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.queue.ShowQueue;
import dev.seatrush.engine.queue.WaitEstimate;
import dev.seatrush.engine.seats.ExtendOutcome;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.HoldStanding;
import dev.seatrush.engine.seats.LostAttempt;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.ReleaseOutcome;
import dev.seatrush.engine.seats.SeatCounts;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.SeatState;
import dev.seatrush.engine.seats.SeatSweeper;
import dev.seatrush.engine.seats.ShowSeats;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One running show (ARCHITECTURE.md 6.1, 6.2, Section 8): its buyers, its queue and gate, its bots,
 * its sweeper, and its end, with the end-of-show check.
 *
 * <p>A conductor, one virtual thread per show, runs the queue on the show's clock (D7: the queue
 * lives in memory, owned by one thread, as 6.7 says): it opens the doors and shuffles the waiting
 * room, lets arrivals join the back, admits buyers through the gate, ends turns that ran out, follows
 * each HTTP buyer's hold as the database has it (a payment captured by a callback or the reconciler
 * makes them done with a ticket; a hold whose time is up and that nothing can buy any more sends them
 * back to choosing), keeps the bots' seat snapshot, stops the bots at sell-out or 3:00 of wall time
 * after the doors opened, and ends the show once the bots have stopped and its HTTP buyers are done.
 * Each bot is a virtual thread of its own ({@link Bot}); the HTTP buyers' actions come in on the
 * caller's thread (the API's requests).
 *
 * <p>The HTTP buyers are the visitor, in a show of the game, or (M5, {@code loadtest} profile only)
 * the buyers of a crowd show, who join one by one through the API ({@link #joinCrowd}) and have no
 * visitor among them. A crowd show has no bots unless its settings give it some.
 *
 * <p>Every buyer's step changes under one lock, the show's; nothing calls the database while it
 * holds that lock: what the conductor reads (the seat counts, the HTTP buyers' holds) it reads
 * before, and it checks again under the lock that nothing changed meanwhile. Seats and payments go
 * through {@link SeatService} and {@link PaymentService}, the same code for the visitor and the bots.
 * The queue's record goes into {@code buyers}: places and first estimates as buyers join, then each
 * admission, each in a short write of its own (see {@link ShowStore}), which comes before any hold or
 * payment of the buyer's.
 *
 * <p>Added in M5 (ARCHITECTURE.md 6.1): the show ends early when the visitor leaves
 * ({@code visitor_left}) or starts another show ({@code replaced}), and, in a show whose visitor polls
 * ({@link #watchPolls}), when the visitor's page goes quiet ({@code quiet}): 60 s after the last poll,
 * or once the pause of a hidden page has run out. While the page is hidden ({@link #away}) the
 * visitor's turn and hold pause, for up to 3 minutes in all per show.
 */
public final class LiveShow implements Bot.Stage {

	/** A buyer's step ({@code phase} in the API, Section 5). */
	public enum Phase {

		/** A bot whose arrival time has not come, or a crowd buyer the conductor has not placed yet. */
		ARRIVING("arriving"),

		/** In the waiting room, before the doors open. */
		DOORS("doors"),

		QUEUE("queue"),

		/** Admitted: choosing a seat. */
		TURN("turn"),

		/** Holding a seat. */
		HELD("held"),

		/** Holding a seat whose payment timed out ({@code 202}). */
		PAYING("paying"),

		DONE("done");

		private final String apiName;

		Phase(String apiName) {
			this.apiName = apiName;
		}

		public String apiName() {
			return this.apiName;
		}

	}

	/** Why the bots stopped (D21). */
	enum BotsStop {

		SOLD_OUT("sold_out"),

		TIME_CAP("time_cap");

		final String endReason;

		BotsStop(String endReason) {
			this.endReason = endReason;
		}

	}

	/** The end reasons a request can ask for (Section 5's {@code endReason}). */
	public static final String VISITOR_LEFT = "visitor_left";

	public static final String REPLACED = "replaced";

	public static final String QUIET = "quiet";

	/** The engine's services a show uses. */
	record Services(SeatService seats, PaymentService payments, ShowStore store, ShowCheck check, OpenShows openShows,
			JsonMapper json, Clock wallClock, SeatRequestTimes seatRequestTimes) {
	}

	/** A buyer in the show. Fields other than the finals are guarded by the show's lock. */
	static final class Buyer {

		final UUID id;

		final BuyerKind kind;

		final @Nullable BotPlan plan;

		final long arrivalAtMs;

		final CompletableFuture<Boolean> admitted = new CompletableFuture<>();

		/** A crowd buyer who joined after the doors opened: completed once the conductor placed them. */
		final CompletableFuture<Void> placed = new CompletableFuture<>();

		Phase phase;

		int place;

		/** Show time the wait counts from: max(arrival, doors open) (6.2). */
		long waitFromMs;

		@Nullable WaitEstimate firstEstimate;

		int admissionSequence;

		long admittedAtMs = -1;

		boolean overlappedSkip;

		long turnEndsAtMs;

		int turnExtensionsLeft;

		/** The visitor's turn, paused while they are away (6.1): {@link #turnLeftMs} is what is left. */
		boolean paused;

		long turnLeftMs;

		@Nullable UUID holdId;

		int seatId;

		long heldUntilMs;

		int holdExtensionsLeft;

		/** Whether the hold's end was pushed ahead for the visitor's pause, and is to be pulled back. */
		boolean holdPushed;

		@Nullable UUID paymentId;

		boolean madePayment;

		/** An HTTP buyer's payment answered last (any answer naming one), for {@code you.payment} (M5). */
		@Nullable UUID lastPaymentId;

		/** An HTTP buyer's payments whose {@code 202} said {@code staged: true} (M5). */
		final Set<UUID> stagedPayments = new HashSet<>();

		/** A crowd buyer's first payment is staged for 1 in 10 of them (Section 12); the visitor's always is. */
		boolean stagedFirst;

		/** When the conductor last asked how this crowd buyer's paying hold stands, in show time. */
		long paymentCheckAtMs = NEVER;

		/**
		 * Actions in progress, and since M5's second review the statements that move the visitor's hold's
		 * end for a pause ({@link #shiftVisitorHold}): the conductor leaves a busy buyer's turn and hold
		 * alone, and a pay request's {@code hold_expired} does not end the hold while another is running.
		 */
		int busy;

		@Nullable BuyerOutcome outcome;

		Buyer(UUID id, BuyerKind kind, @Nullable BotPlan plan, long arrivalAtMs, Phase phase) {
			this.id = id;
			this.kind = kind;
			this.plan = plan;
			this.arrivalAtMs = arrivalAtMs;
			this.phase = phase;
		}

		boolean http() {
			return this.kind != BuyerKind.BOT;
		}

		@Override
		public String toString() {
			return this.kind + " " + this.id;
		}

	}

	/** This show's counters, for {@code /state} and the engine report. */
	public record Counters(long triedTakenSeats, long races, long botAttemptsOnHeldSeats, long paymentsRetried,
			long secondTicketsRefused) {
	}

	/**
	 * The conductor looks at the show again this many ms of show time after a look began, or sooner:
	 * when the gate's next token or the next arrival is due, and at once when a crowd buyer waits to be
	 * placed. An end asked for (the visitor leaves, or a new show replaces this one) cuts the wait
	 * short, and the show then ends with no further look. A look's own work takes wall time, and during
	 * a fast-forward each wall millisecond is 8 of show time, so two looks can be further apart than
	 * this (ARCHITECTURE.md 6.1; changed after M4's third review, which found "at most this many ms
	 * apart" untrue, and after M6's sixth review, which found the crowd buyer and the end asked for
	 * left out).
	 */
	static final long TICK_MS = 50;

	/**
	 * The seat counts are read whenever the gate may admit, and otherwise at the first look this many
	 * ms of show time or more after their last read, so up to a look's gap later (6.2).
	 */
	static final long COUNTS_EVERY_MS = 250;

	/**
	 * How often the conductor asks how an HTTP buyer's hold stands while its payment is open
	 * ({@code 202}) and the hold has time left, in show time. Once the hold's time is up it asks at
	 * every look.
	 */
	static final long VISITOR_PAYMENT_EVERY_MS = 1_000;

	/** Long before any show time, for "not done yet"; show times are never negative. */
	static final long NEVER = -1_000_000_000_000L;

	/** How long the end waits for its bots and the HTTP buyers' requests, and for the show's payments. */
	static final Duration THREADS_WAIT = Duration.ofSeconds(60);

	static final Duration PAYMENTS_WAIT = Duration.ofSeconds(30);

	/** How long a crowd buyer's join waits for the conductor to place them, once the doors are open. */
	static final Duration PLACE_WAIT = Duration.ofSeconds(5);

	private static final Logger logger = LoggerFactory.getLogger(LiveShow.class);

	private final UUID id;

	private final long seed;

	private final ShowSettings settings;

	private final ShowClock clock;

	private final WallClock wall;

	private final ShowSeats seats;

	private final Services services;

	private final int[] ranks;

	private final long createdWallNanos;

	private final ReentrantLock lock = new ReentrantLock();

	/** Serializes the writes of {@code shows.speed}, each of the clock's speed when it is written. */
	private final ReentrantLock speedWrites = new ReentrantLock();

	/** The speed {@code shows.speed} was last given (1, the column's default, at first). Guarded by speedWrites. */
	private int recordedSpeed = ShowClock.NORMAL_SPEED;

	/**
	 * Serializes the pushes and pulls of the visitor's hold for a pause (M5), and the visitor's hold
	 * extensions (after M5's review), each a statement run outside the show's lock; nothing takes the
	 * show's lock and then waits for this one. Each also runs with the visitor marked busy.
	 */
	private final ReentrantLock pauseShifts = new ReentrantLock();

	private final Map<UUID, Buyer> buyers = new HashMap<>();

	/** The visitor; null in a crowd show. */
	private final @Nullable Buyer visitor;

	/** The buyers who act through the API: the visitor, or a crowd's buyers. Guarded by the lock. */
	private final List<Buyer> httpBuyers = new ArrayList<>();

	/** Crowd buyers who joined after the doors opened, for the conductor to place. Guarded by the lock. */
	private final List<Buyer> pendingJoins = new ArrayList<>();

	/** Bots that arrive after the doors open, by arrival time. */
	private final List<Buyer> arrivals = new ArrayList<>();

	private int nextArrival;

	private final ShowQueue<Buyer> queue;

	private final Set<Buyer> choosing = new HashSet<>();

	private final Set<Buyer> holding = new HashSet<>();

	/**
	 * The releases running now. The gate counts each as a buyer choosing: the seat a release frees can be
	 * in the counts before its buyer is back to choosing. Guarded by the lock.
	 */
	private int releasing;

	private final SplittableRandom shuffleRandom;

	/** Which crowd buyers' first payments are staged (a third stream of the seed). Guarded by the lock. */
	private final SplittableRandom crowdRandom;

	/** Fast-forwards, in show time: {start, end}; end is Long.MAX_VALUE while one runs. */
	private final List<long[]> fastForwards = new ArrayList<>();

	private final LongAdder botAttemptsOnHeldSeats = new LongAdder();

	private final LongAdder botAttemptsOnYourSeat = new LongAdder();

	private final List<Thread> botThreads = Collections.synchronizedList(new ArrayList<>());

	private final CompletableFuture<ShowResult> result = new CompletableFuture<>();

	private volatile int[] snapshot = new int[0];

	private volatile SeatCounts counts;

	private volatile boolean botsStopped;

	private volatile boolean ending;

	private volatile boolean abandoned;

	/**
	 * The end a request asked for ({@link #VISITOR_LEFT}, {@link #REPLACED}): set once, under the lock.
	 * Setting it wakes the conductor, which ends the show as soon as it sees it: at once if it was
	 * waiting, for the doors or for its next look, or else when the look under way is done, with no
	 * further look (corrected after M6's sixth review: this said "at its next look"). Nothing is
	 * admitted after it is set.
	 */
	private volatile @Nullable String endRequested;

	/** Whether the visitor's page polls this show, so it ends when the page goes quiet (M5). */
	private volatile boolean watchPolls;

	/** Whether crowd buyers wait for the conductor to place them; it then looks at once. */
	private volatile boolean joinsWaiting;

	// Guarded by lock, or used by the conductor alone. NEVER, not Long.MIN_VALUE: now - NEVER must not overflow.
	private long snapshotAtMs = NEVER;

	private long countsAtMs = NEVER;

	/**
	 * When the conductor last asked how the visitor's paying hold stands (a crowd's buyers keep their own,
	 * {@link Buyer#paymentCheckAtMs}). Kept by this name: {@code ReviewCapturedBeforeHoldEndTests}, kept
	 * as its reviewer wrote it, reads it.
	 */
	private long visitorPaymentAtMs = NEVER;

	private @Nullable BotsStop botsStop;

	/**
	 * Every seat is sold, as the conductor read the counts: at the sell-out, or after the bots stopped at
	 * 3:00 (a payment still running then can sell the last seats). A sold seat stays sold, so it stays
	 * true. Guarded by the lock.
	 */
	private boolean allSold;

	private volatile @Nullable String endReason;

	private long doorsOpenWallNanos = -1;

	private long saleEndWallNanos = -1;

	private long saleEndShowMs = -1;

	/** Admissions made before the bots stopped (or the show ended): every buyer never admitted waited through them. */
	private int admittedBeforeStop = -1;

	// The visitor's page (M5), guarded by the lock: its last poll, and its pause while hidden (6.1, D19, D21).
	private long lastPollWallNanos;

	/** When the visitor's page said it was hidden, in wall nanos; -1 while it is not. */
	private long awayAtWallNanos = -1;

	/** The pause the visitor had left when this away began, ms of wall time. */
	private long pauseLeftAtAwayMs;

	/** The pause used in earlier aways, ms of wall time. */
	private long pauseUsedMs;

	private @Nullable SeatSweeper sweeper;

	private @Nullable Thread conductor;

	LiveShow(UUID id, long seed, @Nullable UUID visitorId, List<UUID> botIds, ShowSettings settings, ShowClock clock,
			ShowSeats seats, long createdWallNanos, Services services) {
		this.id = id;
		this.seed = seed;
		this.settings = settings;
		this.clock = clock;
		this.wall = clock.wall();
		this.seats = seats;
		this.services = services;
		this.ranks = seats.hall().bestRanks();
		this.createdWallNanos = createdWallNanos;
		this.lastPollWallNanos = createdWallNanos;
		this.counts = new SeatCounts(seats.hall().seatCount(), 0, 0);
		ShowSettings.Queue queueSettings = settings.queue();
		this.queue = new ShowQueue<>(queueSettings.doorsOpenAtMs(), queueSettings.gateRatePerSec(),
				queueSettings.choosingCap(), queueSettings.estimateWindowMs(), queueSettings.estimateMinHistoryMs());
		SplittableRandom root = new SplittableRandom(seed);
		this.shuffleRandom = root.split();
		List<BotPlan> plans = BotPlan.plans(root.split(), settings);
		// After the first two, so a show's shuffle and bot plans are what they were before M5.
		this.crowdRandom = root.split();
		if (plans.size() != botIds.size()) {
			throw new IllegalArgumentException(plans.size() + " plans for " + botIds.size() + " bots");
		}
		if (visitorId != null) {
			Buyer theVisitor = new Buyer(visitorId, BuyerKind.VISITOR, null, 0, Phase.DOORS);
			this.visitor = theVisitor;
			this.buyers.put(visitorId, theVisitor);
			this.httpBuyers.add(theVisitor);
			this.queue.enterWaitingRoom(theVisitor);
		}
		else {
			this.visitor = null;
		}
		for (int i = 0; i < plans.size(); i++) {
			BotPlan plan = plans.get(i);
			Buyer bot = new Buyer(botIds.get(i), BuyerKind.BOT, plan, plan.arrivalAtMs(),
					plan.inWaitingRoom() ? Phase.DOORS : Phase.ARRIVING);
			this.buyers.put(bot.id, bot);
			if (plan.inWaitingRoom()) {
				this.queue.enterWaitingRoom(bot);
			}
			else {
				this.arrivals.add(bot);
			}
		}
		this.arrivals.sort(Comparator.comparingLong((Buyer bot) -> bot.arrivalAtMs)
			.thenComparingInt((bot) -> bot.plan.index()));
	}

	public UUID id() {
		return this.id;
	}

	public long seed() {
		return this.seed;
	}

	/** The visitor's buyer id. In a crowd show, which has no visitor, this throws. */
	public UUID visitorId() {
		return Objects.requireNonNull(this.visitor, "A crowd show has no visitor").id;
	}

	/** Whether this is a crowd show (load-test profile only): HTTP buyers that join one by one, no visitor. */
	public boolean crowd() {
		return this.visitor == null;
	}

	public ShowSettings settings() {
		return this.settings;
	}

	public ShowClock clock() {
		return this.clock;
	}

	public ShowSeats seats() {
		return this.seats;
	}

	/** When the show was created, in nanos of its wall clock. */
	public long createdWallNanos() {
		return this.createdWallNanos;
	}

	/** The end-of-show result, once the show has ended and been checked. */
	public CompletableFuture<ShowResult> result() {
		return this.result;
	}

	/** Bots' failed attempts at seats that were held when they read them (6.3). */
	public long botAttemptsOnHeldSeats() {
		return this.botAttemptsOnHeldSeats.sum();
	}

	/** Bots' failed attempts at the visitor's held seat. */
	public long botAttemptsOnYourSeat() {
		return this.botAttemptsOnYourSeat.sum();
	}

	/** This show's counters now. */
	public Counters counters() {
		return new Counters(this.seats.triedTakenSeats(), this.seats.races(), this.botAttemptsOnHeldSeats.sum(),
				this.seats.paymentsRetried(), this.seats.secondTicketsRefused());
	}

	/** Whether the show is ending or has ended. */
	public boolean ending() {
		return this.ending;
	}

	/** Whether the show is over for its buyers: ending, or asked to end (M5). */
	public boolean over() {
		return this.ending || this.endRequested != null;
	}

	/**
	 * Whether the sale is still on: the show is not ending and nobody asked it to end. Such a show holds
	 * one of the engine's slots (D15, M5); a show that is ending does not.
	 */
	public boolean saleOn() {
		return !over();
	}

	/** Why the show ended or is ending, once that is known. */
	public @Nullable String endReason() {
		String reason = this.endReason;
		return (reason != null) ? reason : this.endRequested;
	}

	/** Whether the buyer acts through the API in this show: the visitor, or one of a crowd's buyers. */
	public boolean hasHttpBuyer(UUID buyerId) {
		this.lock.lock();
		try {
			Buyer buyer = this.buyers.get(buyerId);
			return buyer != null && buyer.http();
		}
		finally {
			this.lock.unlock();
		}
	}

	/** The buyers who act through the API: the visitor, or a crowd's buyers. */
	public List<UUID> httpBuyerIds() {
		this.lock.lock();
		try {
			return this.httpBuyers.stream().map((buyer) -> buyer.id).toList();
		}
		finally {
			this.lock.unlock();
		}
	}

	/** How many buyers have joined the queue so far (a place). */
	public int buyersPlaced() {
		this.lock.lock();
		try {
			int placed = 0;
			for (Buyer buyer : this.buyers.values()) {
				if (buyer.place > 0) {
					placed++;
				}
			}
			return placed;
		}
		finally {
			this.lock.unlock();
		}
	}

	/**
	 * Asks the show to end when the visitor's page goes quiet (M5, D21): 60 s after its last poll, or
	 * once the pause of a hidden page has run out. Only shows played through the API do; a show driven
	 * in-process, as the tests of M4 drive theirs, has no page. Called before {@link #start}.
	 */
	void watchPolls() {
		this.watchPolls = true;
	}

	/** Starts the show: its sweeper, its conductor, and the bots already in the waiting room. */
	void start() {
		this.sweeper = SeatSweeper.start(this.services.seats(), this.seats);
		for (Buyer bot : this.buyers.values()) {
			if (bot.kind == BuyerKind.BOT && bot.phase == Phase.DOORS) {
				startBot(bot);
			}
		}
		this.conductor = Thread.ofVirtual().name("show-" + this.id).start(this::conduct);
	}

	/**
	 * Ends the show at once, as the engine stops: its threads stop and nothing more is written. The
	 * database is thrown away with the container (D6).
	 */
	void abandon() {
		this.abandoned = true;
		this.ending = true;
		this.botsStopped = true;
		this.clock.wakeAll();
		Thread running = this.conductor;
		if (running != null) {
			try {
				running.join(Duration.ofSeconds(10));
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}
	}

	// The HTTP buyers' actions (M5 maps them to the API). The methods without a buyer are the visitor's.

	/** The buyer's show now. */
	public BuyerView view(UUID buyerId) {
		long now = this.clock.nowMs();
		SeatCounts seen = this.counts;
		this.lock.lock();
		try {
			Buyer buyer = buyer(buyerId);
			int ahead = this.queue.ahead(buyer);
			int behind = (ahead < 0) ? -1 : this.queue.waiting() - ahead - 1;
			WaitEstimate estimate = (ahead < 0) ? null : this.queue.estimate(now, ahead);
			WaitEstimate rate = this.queue.doorsOpen() ? this.queue.rate(now) : null;
			WaitEstimate first = buyer.firstEstimate;
			boolean likelySoldOut = ahead >= 0 && ahead >= seen.free() + seen.held();
			Long turnEndsAtMs = null;
			if (buyer.phase == Phase.TURN) {
				turnEndsAtMs = buyer.paused ? now + buyer.turnLeftMs : buyer.turnEndsAtMs;
			}
			UUID lastPayment = buyer.lastPaymentId;
			return new BuyerView(this.id, buyerId, buyer.phase.apiName(), now, this.clock.speed(), buyer.place, ahead,
					behind, (estimate != null) ? estimate.estimateMs() : null,
					(estimate != null) ? estimate.basis().apiName() : null, (first != null) ? first.estimateMs() : null,
					(first != null) ? first.basis().apiName() : null, turnEndsAtMs, buyer.turnExtensionsLeft,
					buyer.holdId, buyer.seatId, (buyer.holdId != null) ? buyer.heldUntilMs : null, buyer.paymentId,
					(buyer.outcome != null) ? buyer.outcome.dbName() : null, this.queue.waiting(), this.choosing.size(),
					(rate != null) ? rate.ratePerSec() : 0, seen.free(), seen.held(), seen.sold(), likelySoldOut,
					this.botAttemptsOnYourSeat.sum(), buyer == this.visitor && this.awayAtWallNanos >= 0,
					buyer.holdExtensionsLeft, lastPayment,
					lastPayment != null && buyer.stagedPayments.contains(lastPayment), over());
		}
		finally {
			this.lock.unlock();
		}
	}

	/**
	 * What the engine keeps of the show once it has ended (M5): each HTTP buyer's last view, their staged
	 * payments, the counters and the result.
	 * @param checked the result; null if the check failed
	 */
	EndedShow ended(@Nullable ShowResult checked) {
		Map<UUID, BuyerView> views = new LinkedHashMap<>();
		for (UUID buyerId : httpBuyerIds()) {
			views.put(buyerId, view(buyerId));
		}
		Map<UUID, Set<UUID>> staged = new HashMap<>();
		this.lock.lock();
		try {
			for (Buyer buyer : this.httpBuyers) {
				if (!buyer.stagedPayments.isEmpty()) {
					staged.put(buyer.id, Set.copyOf(buyer.stagedPayments));
				}
			}
		}
		finally {
			this.lock.unlock();
		}
		return new EndedShow(this.id, this.seed, this.settings.settingsVersion(), this.seats.hall(), crowd(),
				Objects.requireNonNullElse(endReason(), "time_cap"), checked, views, staged, counters(),
				this.seats.changes().cursor());
	}

	/** Whether this buyer's {@code 202} for the payment said {@code staged: true} (Section 5, M5). */
	public boolean paymentStaged(UUID buyerId, UUID paymentId) {
		this.lock.lock();
		try {
			return buyer(buyerId).stagedPayments.contains(paymentId);
		}
		finally {
			this.lock.unlock();
		}
	}

	/**
	 * Skip the wait (6.2): show time runs 8 times faster until the visitor's turn. The order, the
	 * places and the show-time waits do not change.
	 * @throws ShowActionRefused {@code not_in_queue} unless the visitor waits in the queue (a crowd
	 * show has nobody to skip for)
	 */
	public int skip() {
		boolean started = false;
		this.lock.lock();
		try {
			refuseIfEnding();
			if (this.visitor == null || this.visitor.phase != Phase.QUEUE) {
				throw new ShowActionRefused("not_in_queue", "The visitor is not waiting in the queue");
			}
			if (!fastForwarding()) {
				long now = this.clock.nowMs();
				this.clock.setSpeed(ShowClock.FAST_FORWARD_SPEED);
				this.fastForwards.add(new long[] { now, Long.MAX_VALUE });
				started = true;
			}
		}
		finally {
			this.lock.unlock();
		}
		if (started) {
			recordSpeed();
		}
		return ShowClock.FAST_FORWARD_SPEED;
	}

	/** {@link #extendTurnAs} for the visitor. */
	public long extendTurn() {
		return extendTurnAs(visitorId());
	}

	/**
	 * Adds a turn's length to the buyer's turn, up to the extensions allowed (D19).
	 * @return the turn's new end, in show time
	 */
	public long extendTurnAs(UUID buyerId) {
		this.lock.lock();
		try {
			refuseIfEnding();
			Buyer buyer = buyer(buyerId);
			long now = this.clock.nowMs();
			if (buyer.phase != Phase.TURN || (!buyer.paused && now >= buyer.turnEndsAtMs)) {
				throw new ShowActionRefused("not_your_turn", "The buyer has no turn running");
			}
			if (buyer.turnExtensionsLeft <= 0) {
				throw new ShowActionRefused("no_extensions_left", "The turn has used its extensions");
			}
			buyer.turnExtensionsLeft--;
			if (buyer.paused) {
				buyer.turnLeftMs += this.settings.timers().turnMs();
				return now + buyer.turnLeftMs;
			}
			buyer.turnEndsAtMs += this.settings.timers().turnMs();
			return buyer.turnEndsAtMs;
		}
		finally {
			this.lock.unlock();
		}
	}

	/** The visitor holds a seat ({@code fallback}: the suggested seat's button, 6.3). */
	public HoldOutcome hold(int seatId, boolean fallback) {
		return holdAs(visitorId(), seatId, fallback);
	}

	/** An HTTP buyer holds a seat ({@code fallback}: the suggested seat's button, 6.3). */
	public HoldOutcome holdAs(UUID buyerId, int seatId, boolean fallback) {
		Buyer buyer = httpBuyer(buyerId);
		HoldOutcome outcome = hold(buyer, seatId, fallback);
		if (outcome instanceof HoldOutcome.Held held && buyer == this.visitor) {
			// A hold that came while the visitor was away (a request already on its way) pauses too.
			pushIfAway(held.holdId());
		}
		return outcome;
	}

	/** The suggested seat: the best free seat now (6.3). */
	public int suggestedSeat() {
		return this.services.seats().bestFreeSeat(this.seats).orElse(-1);
	}

	/** {@link #extendHoldAs} for the visitor. */
	public ExtendOutcome extendHold(UUID holdId) {
		return extendHoldAs(visitorId(), holdId);
	}

	/**
	 * Adds one hold length to the buyer's hold (D19). The visitor's extension runs under
	 * {@link #pauseShifts}, as the pause's push and pull of the same hold do, so that each statement's
	 * end is in memory before the next statement runs: memory keeps the end the database has. Changed
	 * after M5's review: an away whose push ran between the extension's statement and its write to
	 * memory lost the push in memory, and the conductor sent the visitor back to choosing at the
	 * extension's end while the database held the seat for them until the pushed end
	 * ({@code ExtendWhileAwayTests}). A crowd's buyers have no page, so nothing pushes their holds.
	 */
	public ExtendOutcome extendHoldAs(UUID buyerId, UUID holdId) {
		Buyer buyer = httpBuyer(buyerId);
		boolean visitor = buyer == this.visitor;
		if (visitor) {
			this.pauseShifts.lock();
		}
		try {
			return extendBuyersHold(buyer, holdId);
		}
		finally {
			if (visitor) {
				this.pauseShifts.unlock();
			}
		}
	}

	private ExtendOutcome extendBuyersHold(Buyer buyer, UUID holdId) {
		begin(buyer, false);
		ExtendOutcome outcome = null;
		try {
			outcome = this.services.seats().extend(this.seats, buyer.id, holdId);
			return outcome;
		}
		finally {
			this.lock.lock();
			try {
				buyer.busy--;
				if (outcome instanceof ExtendOutcome.Extended extended && holdId.equals(buyer.holdId)) {
					buyer.heldUntilMs = extended.heldUntilMs();
					buyer.holdExtensionsLeft = extended.extensionsLeft();
				}
				applyStop(buyer);
			}
			finally {
				this.lock.unlock();
			}
		}
	}

	/** {@link #releaseAs} for the visitor. */
	public ReleaseOutcome release(UUID holdId) {
		return releaseAs(visitorId(), holdId);
	}

	/**
	 * The buyer lets their seat go ("Pick a different seat"), and chooses again with a new turn. While it
	 * runs, the gate counts the buyer as choosing ({@link #releasing}).
	 */
	public ReleaseOutcome releaseAs(UUID buyerId, UUID holdId) {
		Buyer buyer = httpBuyer(buyerId);
		begin(buyer, true);
		ReleaseOutcome outcome = null;
		try {
			outcome = this.services.seats().release(this.seats, buyer.id, holdId);
			return outcome;
		}
		finally {
			this.lock.lock();
			try {
				buyer.busy--;
				this.releasing--;
				if (outcome instanceof ReleaseOutcome.Released && holdId.equals(buyer.holdId)
						&& (buyer.phase == Phase.HELD || buyer.phase == Phase.PAYING)) {
					this.holding.remove(buyer);
					backToChoosing(buyer, this.clock.nowMs());
				}
				applyStop(buyer);
			}
			finally {
				this.lock.unlock();
			}
		}
	}

	/**
	 * The visitor pays for their hold. Their first payment in the show is staged to time out (6.4).
	 */
	public PaymentAnswer pay(String idempotencyKey, UUID holdId, int amountCoins) {
		return payAs(visitorId(), idempotencyKey, holdId, amountCoins);
	}

	/**
	 * An HTTP buyer pays for their hold. The visitor's first payment in the show is staged to time out
	 * (6.4); a crowd buyer's first payment is, for 1 in 10 of them (Section 12).
	 */
	public PaymentAnswer payAs(UUID buyerId, String idempotencyKey, UUID holdId, int amountCoins) {
		return pay(httpBuyer(buyerId), idempotencyKey, holdId, amountCoins, false);
	}

	/**
	 * The visitor's page is hidden (D19, 6.1): their turn and hold pause, for up to the show's pause in
	 * all ({@code timers.awayLimitMs}, 3 minutes), and any fast-forward stops. The hold's end is pushed
	 * ahead by the pause left, so neither the sweeper nor another buyer can take the seat meanwhile; the
	 * turn, which lives in memory, stops counting. The first poll after this ({@link #polled}) restores
	 * what was left of both and counts the pause used. A page hidden again while already away changes
	 * nothing. A crowd show's buyers have no page: for them this does nothing. The push runs with the
	 * visitor marked busy, decided under the lock ({@link #shiftVisitorHold}).
	 * @return the pause left, ms of wall time, counted from now
	 */
	public long away(UUID buyerId) {
		Buyer buyer = httpBuyer(buyerId);
		if (buyer != this.visitor) {
			return 0;
		}
		boolean stoppedFastForward = false;
		UUID push = null;
		long pushMs = 0;
		long left;
		this.pauseShifts.lock();
		try {
			this.lock.lock();
			try {
				refuseIfEnding();
				long wallNow = this.wall.nanos();
				if (this.awayAtWallNanos >= 0) {
					return pauseLeftLocked(wallNow);
				}
				long now = this.clock.nowMs();
				this.awayAtWallNanos = wallNow;
				this.pauseLeftAtAwayMs = Math.max(0, this.settings.timers().awayLimitMs() - this.pauseUsedMs);
				left = this.pauseLeftAtAwayMs;
				if (fastForwarding()) {
					endFastForward(now);
					stoppedFastForward = true;
				}
				if (buyer.phase == Phase.TURN && !buyer.paused) {
					buyer.paused = true;
					buyer.turnLeftMs = Math.max(0, buyer.turnEndsAtMs - now);
				}
				if ((buyer.phase == Phase.HELD || buyer.phase == Phase.PAYING) && buyer.holdId != null
						&& !buyer.holdPushed && left > 0) {
					push = buyer.holdId;
					pushMs = left;
					buyer.busy++;
				}
			}
			finally {
				this.lock.unlock();
			}
			if (push != null) {
				shiftVisitorHold(push, pushMs, true);
			}
		}
		finally {
			this.pauseShifts.unlock();
		}
		if (stoppedFastForward) {
			recordSpeed();
		}
		return left;
	}

	/**
	 * An HTTP buyer polled the show ({@code GET /state}): the page is alive. For the visitor, the first
	 * poll after {@link #away} restores the turn's and the hold's remaining times and counts the pause
	 * used; away for longer than the pause they had, the time beyond it counts against both timers.
	 */
	public void polled(UUID buyerId) {
		Buyer buyer = httpBuyer(buyerId);
		this.lock.lock();
		try {
			this.lastPollWallNanos = this.wall.nanos();
			if (buyer != this.visitor || this.awayAtWallNanos < 0) {
				return;
			}
		}
		finally {
			this.lock.unlock();
		}
		UUID pull = null;
		long pullMs = 0;
		this.pauseShifts.lock();
		try {
			this.lock.lock();
			try {
				if (this.awayAtWallNanos < 0) {
					return;
				}
				long awayMs = TimeUnit.NANOSECONDS.toMillis(this.wall.nanos() - this.awayAtWallNanos);
				long used = Math.min(awayMs, this.pauseLeftAtAwayMs);
				long over = awayMs - used;
				this.pauseUsedMs += used;
				this.awayAtWallNanos = -1;
				long now = this.clock.nowMs();
				if (buyer.paused) {
					buyer.paused = false;
					buyer.turnEndsAtMs = now + Math.max(0, buyer.turnLeftMs - over);
				}
				if (buyer.holdPushed && buyer.holdId != null && this.pauseLeftAtAwayMs - used > 0) {
					// Pushed by the pause left (at the away, or less for a hold that came later): what the
					// pause did not use goes back, so the hold has what it had left when it was paused.
					pull = buyer.holdId;
					pullMs = this.pauseLeftAtAwayMs - used;
					buyer.busy++;
				}
				buyer.holdPushed = false;
			}
			finally {
				this.lock.unlock();
			}
			if (pull != null) {
				shiftVisitorHold(pull, pullMs, false);
			}
		}
		finally {
			this.pauseShifts.unlock();
		}
	}

	/**
	 * The visitor leaves ({@code POST /leave}, the page's {@code pagehide}): the show ends early,
	 * {@code visitor_left}, and the visitor's outcome is {@code left} unless they were done already.
	 * @return false if the show was already over
	 */
	public boolean leave(UUID buyerId) {
		Buyer buyer = httpBuyer(buyerId);
		if (buyer != this.visitor) {
			// A crowd buyer who left the queue while the gate admitted later places would count as passed
			// over (6.6), and one buyer must not end a crowd's show: the load test's buyers do not leave.
			throw new ShowActionRefused("not_your_turn", "A crowd's buyer cannot leave the show");
		}
		return endEarly(VISITOR_LEFT, true);
	}

	/**
	 * Ends the show early (M5): the visitor started another show ({@code replaced}, D15). Its bots stop,
	 * its holds are released and its payments settle as at any end.
	 * @return false if the show was already over
	 */
	public boolean endEarly(String reason) {
		return endEarly(reason, false);
	}

	/**
	 * Asks the conductor to end the show. Under the lock, so the gate admits nobody after it: the
	 * out-of-order check counts as passed over a buyer never admitted whose place is earlier than that
	 * of a buyer admitted while they waited (6.6), and a visitor who leaves the queue must not be one
	 * (M4's review). The admissions made by now are those made before the show stopped.
	 */
	private boolean endEarly(String reason, boolean visitorLeaves) {
		boolean stoppedFastForward = false;
		this.lock.lock();
		try {
			if (over()) {
				return false;
			}
			this.endRequested = reason;
			Buyer theVisitor = this.visitor;
			if (visitorLeaves && theVisitor != null && theVisitor.phase != Phase.DONE) {
				stoppedFastForward = fastForwarding();
				done(theVisitor, BuyerOutcome.LEFT);
			}
		}
		finally {
			this.lock.unlock();
		}
		this.clock.wakeAll();
		if (stoppedFastForward) {
			recordSpeed();
		}
		logger.info("Show {}: ending ({})", this.id, reason);
		return true;
	}

	/**
	 * A buyer joins a crowd show (load-test profile only, Section 12): their row is written first, then
	 * they wait in the waiting room until the doors open, or join the back of the queue once the
	 * conductor places them (the conductor writes their place before the gate can admit them, as for
	 * the bots). 1 in 10 crowd buyers have their first payment staged.
	 * @return the buyer's id
	 */
	public UUID joinCrowd() {
		if (!crowd()) {
			throw new IllegalStateException("Show " + this.id + " is not a crowd show");
		}
		this.lock.lock();
		try {
			refuseIfEnding();
		}
		finally {
			this.lock.unlock();
		}
		UUID buyerId = UUID.randomUUID();
		long arrivedAtMs = this.clock.nowMs();
		this.services.store().insertBuyers(this.id, BuyerKind.LOAD, arrivedAtMs, List.of(buyerId));
		Buyer buyer = new Buyer(buyerId, BuyerKind.LOAD, null, arrivedAtMs, Phase.DOORS);
		boolean pending;
		this.lock.lock();
		try {
			refuseIfEnding();
			if (this.allSold) {
				throw new ShowActionRefused("sold_out", "Every seat of show " + this.id + " is sold");
			}
			buyer.stagedFirst = this.crowdRandom.nextInt(10) == 0;
			this.buyers.put(buyerId, buyer);
			this.httpBuyers.add(buyer);
			this.lastPollWallNanos = this.wall.nanos();
			if (!this.queue.doorsOpen()) {
				this.queue.enterWaitingRoom(buyer);
				pending = false;
			}
			else {
				buyer.phase = Phase.ARRIVING;
				this.pendingJoins.add(buyer);
				this.joinsWaiting = true;
				pending = true;
			}
		}
		finally {
			this.lock.unlock();
		}
		if (pending) {
			this.clock.wakeAll();
			try {
				buyer.placed.get(PLACE_WAIT.toMillis(), TimeUnit.MILLISECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			catch (ExecutionException | TimeoutException ex) {
				// The state says "arriving" until the conductor places them.
			}
		}
		return buyerId;
	}

	// What the bots do (Bot.Stage).

	@Override
	public boolean awaitTurn(UUID bot) throws InterruptedException {
		try {
			return buyer(bot).admitted.get();
		}
		catch (ExecutionException ex) {
			return false;
		}
	}

	@Override
	public boolean pause(long showMs) throws InterruptedException {
		return this.clock.awaitShowTime(this.clock.nowMs() + showMs, () -> this.botsStopped);
	}

	@Override
	public boolean botsStopped() {
		return this.botsStopped;
	}

	@Override
	public int[] freeSeats() {
		return this.snapshot;
	}

	@Override
	public int[] ranks() {
		return this.ranks;
	}

	@Override
	public @Nullable HoldOutcome hold(UUID bot, int seatId) {
		HoldOutcome outcome;
		try {
			outcome = hold(buyer(bot), seatId, false);
		}
		catch (ShowActionRefused ex) {
			return null;
		}
		LostAttempt lost = switch (outcome) {
			case HoldOutcome.SeatTaken taken -> taken.attempt();
			case HoldOutcome.SoldOut soldOut -> soldOut.attempt();
			default -> null;
		};
		if (lost != null && lost.seen() == SeatState.HELD) {
			this.botAttemptsOnHeldSeats.increment();
			if (this.visitor != null && this.visitor.id.equals(lost.seenHolder())) {
				this.botAttemptsOnYourSeat.increment();
			}
		}
		return outcome;
	}

	@Override
	public PaymentAnswer pay(UUID bot, String idempotencyKey, UUID holdId, boolean staged) {
		return pay(buyer(bot), idempotencyKey, holdId, this.settings.priceCoins(), staged);
	}

	@Override
	public void leave(UUID bot, BuyerOutcome outcome) {
		this.lock.lock();
		try {
			Buyer buyer = buyer(bot);
			if (buyer.phase != Phase.DONE) {
				done(buyer, outcome);
			}
		}
		finally {
			this.lock.unlock();
		}
	}

	// Holds and payments, for the HTTP buyers and the bots alike.

	private HoldOutcome hold(Buyer buyer, int seatId, boolean fallback) {
		this.lock.lock();
		try {
			refuseIfEnding();
			if (buyer.kind == BuyerKind.BOT && this.botsStopped) {
				throw new ShowActionRefused("show_ended", "The show has stopped its bots");
			}
			// Choosing with time left; or holding already, which the seat service answers (already_holding),
			// unless that hold has run out, which a new hold first frees (6.3). A hold a callback or the
			// reconciler has sold, which the show learns of at its next look, is a ticket, and the seat
			// service answers already_holding for that too.
			boolean choosing = buyer.phase == Phase.TURN
					&& (buyer.paused ? buyer.turnLeftMs > 0 : this.clock.nowMs() < buyer.turnEndsAtMs);
			if (!choosing && buyer.phase != Phase.HELD && buyer.phase != Phase.PAYING) {
				throw new ShowActionRefused("not_your_turn", buyer + " is not choosing a seat");
			}
			buyer.busy++;
		}
		finally {
			this.lock.unlock();
		}
		HoldOutcome outcome = null;
		try {
			awaitAdmissionWritten(buyer);
			long started = System.nanoTime();
			outcome = this.services.seats().hold(this.seats, buyer.id, seatId, fallback);
			this.services.seatRequestTimes().record(System.nanoTime() - started);
			return outcome;
		}
		finally {
			this.lock.lock();
			try {
				buyer.busy--;
				if (outcome instanceof HoldOutcome.Held held
						&& (buyer.phase == Phase.TURN || buyer.phase == Phase.HELD || buyer.phase == Phase.PAYING)) {
					this.choosing.remove(buyer);
					this.holding.add(buyer);
					buyer.phase = Phase.HELD;
					buyer.paused = false;
					buyer.holdId = held.holdId();
					buyer.seatId = held.seatId();
					buyer.heldUntilMs = held.heldUntilMs();
					buyer.holdExtensionsLeft = held.extensionsLeft();
					buyer.holdPushed = false;
					buyer.paymentId = null;
				}
				// A buyer the bots' stop passed over while this hold ran, left without a seat by it.
				applyStop(buyer);
			}
			finally {
				this.lock.unlock();
			}
		}
	}

	private PaymentAnswer pay(Buyer buyer, String idempotencyKey, UUID holdId, int amountCoins, boolean botStaged) {
		boolean staged;
		this.lock.lock();
		try {
			refuseIfEnding();
			if (buyer.phase == Phase.ARRIVING || buyer.phase == Phase.DOORS || buyer.phase == Phase.QUEUE) {
				throw new ShowActionRefused("not_your_turn", buyer + " has not been admitted");
			}
			// The visitor's first payment in the show is staged; a crowd buyer's for 1 in 10 of them; a bot's
			// as its plan says (6.4).
			staged = switch (buyer.kind) {
				case VISITOR -> !buyer.madePayment;
				case LOAD -> !buyer.madePayment && buyer.stagedFirst;
				case BOT -> botStaged;
			};
			buyer.busy++;
		}
		finally {
			this.lock.unlock();
		}
		PaymentAnswer answer = null;
		try {
			awaitAdmissionWritten(buyer);
			answer = this.services.payments()
				.pay(this.seats, buyer.id, idempotencyKey, new PaymentRequest(holdId, amountCoins), staged);
			return answer;
		}
		finally {
			JsonNode body = (answer != null) ? readBody(answer) : null;
			this.lock.lock();
			try {
				buyer.busy--;
				if (answer != null) {
					afterPayment(buyer, holdId, answer.status(), body);
				}
				applyStop(buyer);
			}
			finally {
				this.lock.unlock();
			}
		}
	}

	/**
	 * The buyer's step after a pay request's answer (this request's busy mark already ended). Called with
	 * the lock held. A {@code hold_expired} sends an HTTP buyer back to choosing only when nothing else of
	 * theirs is running and the hold's end in memory has passed; otherwise the conductor decides at its
	 * next look, once nothing of theirs is running, from the end then in memory, which is the database's.
	 * Added after M5's second review: an extension or a pause's push whose show time was read before this
	 * request found the hold run out, but whose statement ran after (waiting for a connection or a row
	 * lock), moved the hold's end on in the database, while this answer had already sent the buyer back to
	 * choosing ({@code HoldShiftRaceTests}).
	 */
	private void afterPayment(Buyer buyer, UUID holdId, int status, @Nullable JsonNode body) {
		String paymentId = text(body, "paymentId");
		if (paymentId != null) {
			buyer.madePayment = true;
			if (buyer.http()) {
				UUID payment = UUID.fromString(paymentId);
				buyer.lastPaymentId = payment;
				if (status == 202 && body != null && body.get("staged") != null && body.get("staged").asBoolean()) {
					buyer.stagedPayments.add(payment);
				}
			}
		}
		boolean ownHold = holdId.equals(buyer.holdId)
				&& (buyer.phase == Phase.HELD || buyer.phase == Phase.PAYING);
		if (status == 201) {
			if (buyer.phase != Phase.DONE) {
				done(buyer, BuyerOutcome.TICKET);
			}
		}
		else if (status == 202 && ownHold) {
			buyer.phase = Phase.PAYING;
			buyer.paymentId = (paymentId != null) ? UUID.fromString(paymentId) : null;
		}
		else if (status == 409 && "hold_expired".equals(text(body, "code")) && ownHold) {
			// Back to choosing with a new turn (6.3); a bot leaves instead.
			long now = this.clock.nowMs();
			if (!buyer.http()) {
				this.holding.remove(buyer);
				done(buyer, BuyerOutcome.HOLD_LOST);
			}
			else if (buyer.busy == 0 && now >= buyer.heldUntilMs) {
				this.holding.remove(buyer);
				backToChoosing(buyer, now);
			}
		}
	}

	/** The answer's JSON body; null if it cannot be read, so the buyer's step is left as it is. */
	private @Nullable JsonNode readBody(PaymentAnswer answer) {
		try {
			return this.services.json().readTree(answer.body());
		}
		catch (RuntimeException ex) {
			logger.warn("Show {}: a payment answer that is not JSON: {}", this.id, answer, ex);
			return null;
		}
	}

	private static @Nullable String text(@Nullable JsonNode body, String field) {
		if (body == null || !body.isObject()) {
			return null;
		}
		JsonNode value = body.get(field);
		return (value != null && value.isString()) ? value.stringValue() : null;
	}

	/**
	 * Waits until the buyer's admission is written (6.2). A hold or a payment writes a row whose foreign
	 * key locks the buyer's row ({@code FOR KEY SHARE}), and the admission's write locks that row
	 * {@code FOR UPDATE}, so the buyer's holds and payments come after it, as {@link ShowStore}'s
	 * admission assumes. A bot's thread waits for the write before it starts; an HTTP buyer sees their
	 * turn as soon as the gate lets them in, and their first hold or payment waits here for the write,
	 * one short statement. Added after M4's review: the visitor's hold could commit before it.
	 * @throws ShowActionRefused {@code show_ended} if the show ended first, {@code not_your_turn} for
	 * a buyer who left the queue without being admitted
	 */
	private void awaitAdmissionWritten(Buyer buyer) {
		if (!buyer.admitted.join()) {
			refuseIfEnding();
			throw new ShowActionRefused("not_your_turn", buyer + " was never admitted");
		}
	}

	/**
	 * Marks an action of an HTTP buyer's as started; refused once the show ends.
	 * @param release whether it is a release, which the gate counts as a buyer choosing while it runs
	 */
	private void begin(Buyer buyer, boolean release) {
		this.lock.lock();
		try {
			refuseIfEnding();
			buyer.busy++;
			if (release) {
				this.releasing++;
			}
		}
		finally {
			this.lock.unlock();
		}
	}

	// The visitor's pause (M5).

	/** The pause left now, ms of wall time. Called with the lock held. */
	private long pauseLeftLocked(long wallNow) {
		if (this.awayAtWallNanos < 0) {
			return Math.max(0, this.settings.timers().awayLimitMs() - this.pauseUsedMs);
		}
		long awayMs = TimeUnit.NANOSECONDS.toMillis(wallNow - this.awayAtWallNanos);
		return Math.max(0, this.pauseLeftAtAwayMs - awayMs);
	}

	/**
	 * A hold the visitor got while away: push its end by the pause left now. Pulled back on the first
	 * poll by what the pause did not use, it then has what it had when it was made.
	 */
	private void pushIfAway(UUID holdId) {
		this.pauseShifts.lock();
		try {
			long pushMs;
			this.lock.lock();
			try {
				Buyer theVisitor = this.visitor;
				if (theVisitor == null || this.awayAtWallNanos < 0 || !holdId.equals(theVisitor.holdId)
						|| theVisitor.holdPushed) {
					return;
				}
				pushMs = pauseLeftLocked(this.wall.nanos());
				if (pushMs <= 0) {
					return;
				}
				theVisitor.busy++;
			}
			finally {
				this.lock.unlock();
			}
			shiftVisitorHold(holdId, pushMs, true);
		}
		finally {
			this.pauseShifts.unlock();
		}
	}

	/**
	 * Pushes the visitor's hold's end ahead ({@code push}) or pulls it back, then writes the new end to
	 * memory and ends the busy mark in one step under the lock. Called with {@link #pauseShifts} held, not
	 * the show's lock, and with the visitor marked busy by the caller, under the lock that decided the
	 * shift, so before the statement reads show time. Until the new end is in memory, the conductor
	 * leaves the hold alone, and a pay request's {@code hold_expired} leaves it to the conductor
	 * ({@link #afterPayment}): neither ends the hold from the end that memory has while the statement
	 * moves the database's. Added after M5's second review: the away's push ran with no busy mark, so in
	 * the hold's last moment the conductor sent the visitor back to choosing from the old end while the
	 * database kept the seat held for them until the pushed end, 3 minutes on
	 * ({@code ReviewAwayPushAtHoldEndTests}, {@code HoldShiftRaceTests}).
	 */
	private void shiftVisitorHold(UUID holdId, long shiftMs, boolean push) {
		Buyer theVisitor = Objects.requireNonNull(this.visitor);
		OptionalLong until = OptionalLong.empty();
		try {
			until = push ? this.services.seats().pushHold(this.seats, theVisitor.id, holdId, shiftMs)
					: this.services.seats().pullHold(this.seats, theVisitor.id, holdId, shiftMs);
		}
		finally {
			this.lock.lock();
			try {
				theVisitor.busy--;
				if (until.isPresent() && holdId.equals(theVisitor.holdId)) {
					theVisitor.heldUntilMs = until.getAsLong();
					if (push) {
						theVisitor.holdPushed = true;
					}
				}
				// A stop that passed the visitor over while this ran (a request of theirs ended meanwhile).
				applyStop(theVisitor);
			}
			finally {
				this.lock.unlock();
			}
		}
	}

	// The conductor.

	private void conduct() {
		try {
			if (this.clock.awaitShowTime(this.settings.queue().doorsOpenAtMs(),
					() -> this.ending || this.endRequested != null)) {
				openDoors();
				while (!this.ending) {
					long now = this.clock.nowMs();
					String end = tick(now);
					if (end != null) {
						this.endReason = end;
						break;
					}
					// A crowd buyer waiting to be placed brings the next look forward (M5).
					boolean reached = this.clock.awaitShowTime(nextLook(now),
							() -> this.ending || this.endRequested != null || this.joinsWaiting);
					if (!reached && (this.ending || this.endRequested != null)) {
						break;
					}
				}
			}
			if (this.endReason == null && this.endRequested != null) {
				this.endReason = this.endRequested;
			}
		}
		catch (Throwable ex) {
			logger.error("Show {}: the conductor failed; the show ends", this.id, ex);
			this.endReason = "error";
		}
		finish();
	}

	private void openDoors() {
		long now = this.clock.nowMs();
		List<ShowStore.PlacedRow> bots = new ArrayList<>();
		List<ShowStore.PlacedRow> rowsWritten = new ArrayList<>();
		this.lock.lock();
		try {
			this.doorsOpenWallNanos = this.wall.nanos();
			for (ShowQueue.Placed<Buyer> placed : this.queue.openDoors(this.shuffleRandom)) {
				Buyer buyer = placed.buyer();
				ShowStore.PlacedRow row = join(buyer, placed.place(), now, placed.place() - 1);
				if (buyer.http()) {
					rowsWritten.add(row);
				}
				else {
					bots.add(row);
				}
			}
		}
		finally {
			this.lock.unlock();
		}
		this.services.store().insertPlaced(this.id, bots);
		// The visitor's row, and those of crowd buyers who joined before the doors, were written then.
		for (ShowStore.PlacedRow row : rowsWritten) {
			this.services.store().place(this.id, row.id(), row.place(), row.firstEstimateMs(), row.estimateBasis());
		}
	}

	/** A buyer takes their place. Called with the lock held. */
	private ShowStore.PlacedRow join(Buyer buyer, int place, long now, int ahead) {
		buyer.place = place;
		buyer.phase = Phase.QUEUE;
		buyer.waitFromMs = Math.max(buyer.arrivalAtMs, this.settings.queue().doorsOpenAtMs());
		WaitEstimate estimate = this.queue.estimate(now, ahead);
		buyer.firstEstimate = estimate;
		return new ShowStore.PlacedRow(buyer.id, buyer.kind, buyer.arrivalAtMs, place, estimate.estimateMs(),
				estimate.basis().apiName());
	}

	/**
	 * One look at the show: an end asked for, the visitor's page gone quiet, arrivals, turns that ran
	 * out, the HTTP buyers' holds, the seat counts, the bots' stop, the gate, the snapshot, the speed's
	 * record, the end.
	 * @return the end reason, if the show ends now
	 */
	private @Nullable String tick(long now) {
		String requested = this.endRequested;
		if (requested != null) {
			return requested;
		}
		if (quiet()) {
			return QUIET;
		}
		List<ShowStore.PlacedRow> joined = new ArrayList<>();
		List<Buyer> arrived = new ArrayList<>();
		List<ShowStore.PlacedRow> crowdJoined = new ArrayList<>();
		List<Buyer> crowdPlaced = new ArrayList<>();
		List<Buyer> crowdSoldOut = new ArrayList<>();
		this.lock.lock();
		try {
			while (!this.botsStopped && this.nextArrival < this.arrivals.size()
					&& this.arrivals.get(this.nextArrival).arrivalAtMs <= now) {
				Buyer bot = this.arrivals.get(this.nextArrival++);
				ShowQueue.Placed<Buyer> placed = this.queue.arrive(bot);
				joined.add(join(bot, placed.place(), now, this.queue.waiting() - 1));
				arrived.add(bot);
			}
			for (Buyer buyer : this.pendingJoins) {
				ShowQueue.Placed<Buyer> placed = this.queue.arrive(buyer);
				crowdJoined.add(join(buyer, placed.place(), now, this.queue.waiting() - 1));
				crowdPlaced.add(buyer);
			}
			this.pendingJoins.clear();
			this.joinsWaiting = false;
			if (this.allSold && !crowdPlaced.isEmpty()) {
				// Joined as the last seat sold: no seat will be free for them.
				this.queue.leave(crowdPlaced::contains);
				crowdPlaced.forEach((buyer) -> done(buyer, BuyerOutcome.SOLD_OUT));
				crowdSoldOut.addAll(crowdPlaced);
			}
			for (Buyer buyer : List.copyOf(this.choosing)) {
				if (buyer.busy == 0 && !buyer.paused && now >= buyer.turnEndsAtMs) {
					done(buyer, BuyerOutcome.TURN_LOST);
				}
			}
		}
		finally {
			this.lock.unlock();
		}
		this.services.store().insertPlaced(this.id, joined);
		arrived.forEach(this::startBot);
		// A crowd buyer's row was written when they joined; their place is written before the gate runs.
		for (ShowStore.PlacedRow row : crowdJoined) {
			this.services.store().place(this.id, row.id(), row.place(), row.firstEstimateMs(), row.estimateBasis());
		}
		crowdSoldOut.forEach((buyer) -> buyer.admitted.complete(false));
		crowdPlaced.forEach((buyer) -> buyer.placed.complete(null));
		// Before the gate counts the buyers choosing: an HTTP buyer may go back to choosing now. A bot's
		// own thread learns what became of its hold from its payment's answer.
		checkHttpHolds(now);

		boolean gateMayAdmit;
		// Counted before the seats are read: a hold that commits after the read, whose seat the counts
		// still have free, still has its buyer counted as choosing (admit).
		int choosingBeforeRead;
		this.lock.lock();
		try {
			choosingBeforeRead = gateChoosing();
			gateMayAdmit = this.queue.waiting() > 0 && this.queue.nextTokenAtMs(now) <= now
					&& choosingBeforeRead < this.settings.queue().choosingCap();
		}
		finally {
			this.lock.unlock();
		}
		if (gateMayAdmit || now - this.countsAtMs >= COUNTS_EVERY_MS) {
			this.counts = this.services.seats().counts(this.seats, now);
			this.countsAtMs = now;
		}
		if (this.counts.soldOut()) {
			soldOut(now);
		}
		if (!this.botsStopped && this.wall.nanos() - this.doorsOpenWallNanos >= TimeUnit.MILLISECONDS
			.toNanos(this.settings.bots().stopAfterWallMs())) {
			stopBots(BotsStop.TIME_CAP, now);
		}
		if (gateMayAdmit) {
			admit(now, choosingBeforeRead);
		}
		if (now - this.snapshotAtMs >= this.settings.bots().snapshotEveryMs()) {
			this.snapshot = this.services.seats().freeSeats(this.seats, now);
			this.snapshotAtMs = now;
		}
		// A fast-forward may have ended outside a skip or an admission (the visitor done in the queue).
		recordSpeed();

		this.lock.lock();
		try {
			// botsStop, not botsStopped: an engine that stops sets the flag alone (abandon).
			BotsStop stopped = this.botsStop;
			if (stopped != null && httpBuyersDone()) {
				return stopped.endReason;
			}
		}
		finally {
			this.lock.unlock();
		}
		if (this.wall.nanos() - this.createdWallNanos >= TimeUnit.MILLISECONDS
			.toNanos(this.settings.limits().showCeilingWallMs())) {
			return "time_cap";
		}
		return null;
	}

	/**
	 * Whether the visitor's page has gone quiet (M5, D21): no poll for {@code quietAfterWallMs} (60 s);
	 * while the page said it was hidden, not before its pause has run out either. A crowd show goes
	 * quiet when none of its buyers has polled or joined for as long. Only shows played through the API
	 * watch their polls ({@link #watchPolls}).
	 */
	private boolean quiet() {
		if (!this.watchPolls) {
			return false;
		}
		this.lock.lock();
		try {
			long deadline = this.lastPollWallNanos
					+ TimeUnit.MILLISECONDS.toNanos(this.settings.limits().quietAfterWallMs());
			if (this.awayAtWallNanos >= 0) {
				deadline = Math.max(deadline,
						this.awayAtWallNanos + TimeUnit.MILLISECONDS.toNanos(this.pauseLeftAtAwayMs));
			}
			return this.wall.nanos() - deadline >= 0;
		}
		finally {
			this.lock.unlock();
		}
	}

	/** Whether every HTTP buyer is done. Called with the lock held. */
	private boolean httpBuyersDone() {
		for (Buyer buyer : this.httpBuyers) {
			if (buyer.phase != Phase.DONE) {
				return false;
			}
		}
		return this.pendingJoins.isEmpty();
	}

	/**
	 * When to look again: the gate's next token, the next arrival, or one tick on. A token the gate
	 * has already and that this look did not use means the gate waits for seats, its only other rule;
	 * the counts that tell when seats free up are read again at the next tick. (Changed after M4's
	 * review: such a token made the next look come 1 ms later, so the conductor read the counts about
	 * once a millisecond of show time for as long as the gate waited for seats, as it does in the last
	 * seconds of every sold-out show.)
	 */
	private long nextLook(long now) {
		long next = now + TICK_MS;
		this.lock.lock();
		try {
			if (!this.botsStopped && this.nextArrival < this.arrivals.size()) {
				next = Math.min(next, this.arrivals.get(this.nextArrival).arrivalAtMs);
			}
			if (this.queue.waiting() > 0 && gateChoosing() < this.settings.queue().choosingCap()) {
				long token = this.queue.nextTokenAtMs(now);
				if (token > now) {
					next = Math.min(next, token);
				}
			}
		}
		finally {
			this.lock.unlock();
		}
		return Math.max(next, now + 1);
	}

	/**
	 * The gate (6.2): admits the head of the queue if a token, the choosing cap and the free seats allow.
	 * The free seats come from the counts this look read, and they are compared with the buyers choosing
	 * as they were just before that read, or now if more have come back to choosing since. Compared with
	 * the buyers choosing now only, a hold that committed after the read (its buyer no longer choosing,
	 * its seat still free in the counts) let in a buyer for whom no seat was free (changed after M4's
	 * second review, whose {@code ReviewGateFreeSeatsTests} shows it). Nobody is admitted once the show
	 * was asked to end (M5).
	 * @param choosingBeforeRead {@link #gateChoosing()} just before the counts were read
	 */
	private void admit(long now, int choosingBeforeRead) {
		ShowQueue.Admission<Buyer> admission;
		SeatCounts seen = this.counts;
		this.lock.lock();
		try {
			if (this.endRequested != null) {
				return;
			}
			int choosingNow = Math.max(choosingBeforeRead, gateChoosing());
			admission = this.queue.admit(now, choosingNow, seen::free);
			if (admission == null) {
				return;
			}
			Buyer buyer = admission.buyer();
			buyer.admissionSequence = admission.sequence();
			buyer.admittedAtMs = now;
			buyer.overlappedSkip = overlapsFastForward(buyer.waitFromMs, now);
			toTurn(buyer, now);
			// In the stream with the turn, so a state that shows the turn shows the admission too (M5).
			this.seats.changes().admitted(now);
			if (buyer == this.visitor && fastForwarding()) {
				endFastForward(now);
			}
		}
		finally {
			this.lock.unlock();
		}
		Buyer buyer = admission.buyer();
		this.services.store().admit(this.id, buyer.id, admission.sequence(), now, buyer.overlappedSkip);
		recordSpeed();
		// After the admission's write has committed: the buyer's own holds and payments, which lock
		// its row for their foreign keys, wait for this (a bot's thread, and an HTTP buyer's hold or pay
		// request: awaitAdmissionWritten).
		buyer.admitted.complete(true);
	}

	/**
	 * Writes the clock's speed to {@code shows.speed} if it changed since the last write. Outside the
	 * show's lock, so two changes can race to write; each write reads the speed under a lock of its
	 * own, so the last one written is the clock's. Called where the speed changes (a skip, the
	 * visitor's admission, the bots' stop, the end) and at every look, so a fast-forward that ends
	 * elsewhere is written within a look. (Changed after M4's review: only a skip and the visitor's
	 * admission wrote it, so a fast-forward that ended with the visitor done in the queue, at a
	 * sell-out, left 8 in the row until the show's end, after the wait for its payments.)
	 */
	private void recordSpeed() {
		this.speedWrites.lock();
		try {
			int speed = this.clock.speed();
			if (speed != this.recordedSpeed) {
				this.services.store().speed(this.id, speed);
				this.recordedSpeed = speed;
			}
		}
		finally {
			this.speedWrites.unlock();
		}
	}

	/** A look at one HTTP buyer's hold (see {@link #checkHttpHolds}). */
	private record HoldLook(Buyer buyer, UUID holdId, int seatId, boolean timeUp) {
	}

	/**
	 * The HTTP buyers' holds, as the database has them (6.1, 6.3, 6.4). A hold's time running out does
	 * not end it: until its seat is swept or taken, a payment open for it can still buy the seat
	 * ({@code settle()}, 6.4 step 3), and on the callback and reconciler paths nothing tells the show.
	 * So once a hold's time is up the conductor asks at every look, and sends the buyer back to choosing
	 * with a new turn only when nothing can buy the seat with the hold any more (its seat swept, taken
	 * or released, or no payment open for it); a seat sold with the hold, then or before, makes the
	 * buyer done with a ticket. While the hold has time left and its payment is open ({@code paying}),
	 * it asks once a second of show time, for a callback or the reconciler capturing the payment. Added
	 * after M4's review: the conductor sent the visitor back to choosing as soon as the hold's time was
	 * up, before it looked at the payment, so a payment captured in the second before (or until the
	 * sweep after) left a visitor with a ticket choosing a seat again. M5: for every HTTP buyer, the
	 * visitor or a crowd's buyers.
	 */
	private void checkHttpHolds(long now) {
		List<HoldLook> looks = new ArrayList<>();
		this.lock.lock();
		try {
			for (Buyer buyer : this.httpBuyers) {
				if ((buyer.phase != Phase.HELD && buyer.phase != Phase.PAYING) || buyer.busy > 0 || buyer.holdId == null) {
					continue;
				}
				boolean timeUp = now >= buyer.heldUntilMs;
				if (!timeUp) {
					long lastLook = (buyer == this.visitor) ? this.visitorPaymentAtMs : buyer.paymentCheckAtMs;
					if (buyer.phase != Phase.PAYING || now - lastLook < VISITOR_PAYMENT_EVERY_MS) {
						continue;
					}
					if (buyer == this.visitor) {
						this.visitorPaymentAtMs = now;
					}
					else {
						buyer.paymentCheckAtMs = now;
					}
				}
				looks.add(new HoldLook(buyer, buyer.holdId, buyer.seatId, timeUp));
			}
		}
		finally {
			this.lock.unlock();
		}
		for (HoldLook look : looks) {
			HoldStanding standing = this.services.seats().holdStanding(this.seats, look.seatId(), look.holdId());
			this.lock.lock();
			try {
				Buyer buyer = look.buyer();
				// A request of the buyer's that came meanwhile says for itself what became of the hold.
				if (!look.holdId().equals(buyer.holdId) || buyer.busy > 0
						|| (buyer.phase != Phase.HELD && buyer.phase != Phase.PAYING)) {
					continue;
				}
				if (standing == HoldStanding.SOLD) {
					done(buyer, BuyerOutcome.TICKET);
				}
				else if (look.timeUp() && (standing == HoldStanding.HELD || standing == HoldStanding.GONE)) {
					this.holding.remove(buyer);
					backToChoosing(buyer, now);
				}
			}
			finally {
				this.lock.unlock();
			}
		}
	}

	/** The bots stop (D21): at sell-out, or 3:00 of wall time after the doors opened. */
	private void stopBots(BotsStop why, long now) {
		List<Buyer> leaving = new ArrayList<>();
		this.lock.lock();
		try {
			if (this.botsStopped) {
				return;
			}
			this.botsStopped = true;
			this.botsStop = why;
			if (why == BotsStop.SOLD_OUT) {
				this.allSold = true;
			}
			this.saleEndWallNanos = this.wall.nanos();
			this.saleEndShowMs = now;
			this.admittedBeforeStop = this.queue.admitted();
			BuyerOutcome outcome = (why == BotsStop.SOLD_OUT) ? BuyerOutcome.SOLD_OUT : BuyerOutcome.STOPPED;
			for (Buyer buyer : this.queue.queued()) {
				if (buyer.kind == BuyerKind.BOT || why == BotsStop.SOLD_OUT) {
					leaving.add(buyer);
				}
			}
			this.queue.leave(leaving::contains);
			for (Buyer buyer : leaving) {
				done(buyer, outcome);
			}
			// A buyer whose request is running is passed over; the stop applies once it has ended.
			for (Buyer buyer : List.copyOf(this.choosing)) {
				applyStop(buyer);
			}
		}
		finally {
			this.lock.unlock();
		}
		for (Buyer buyer : leaving) {
			buyer.admitted.complete(false);
		}
		this.clock.wakeAll();
		// The visitor done in the queue at a sell-out ends their fast-forward.
		recordSpeed();
		logger.info("Show {}: the bots stopped ({}) at {} ms of show time", this.id, why.endReason, now);
	}

	/**
	 * Every seat is sold, as the counts say. Before the bots have stopped, they stop now (sold out).
	 * After they stopped at 3:00, only the HTTP buyers can still be queued or choosing, and no seat will
	 * be free for them again: they are done ({@code sold_out}), as at a sell-out. Added after M4's second
	 * review: a bot's payment still running at the 3:00 stop could sell the last seats, and a visitor
	 * still in the queue then waited, the gate never admitting them, until the show's 30-minute ceiling.
	 */
	private void soldOut(long now) {
		if (!this.botsStopped) {
			stopBots(BotsStop.SOLD_OUT, now);
			return;
		}
		List<Buyer> left = new ArrayList<>();
		this.lock.lock();
		try {
			// botsStop, not botsStopped: an engine that stops sets the flag alone (abandon).
			if (this.allSold || this.botsStop == null) {
				return;
			}
			this.allSold = true;
			for (Buyer buyer : this.httpBuyers) {
				if (buyer.phase == Phase.QUEUE) {
					left.add(buyer);
				}
			}
			this.queue.leave(left::contains);
			for (Buyer buyer : left) {
				done(buyer, BuyerOutcome.SOLD_OUT);
			}
			for (Buyer buyer : List.copyOf(this.choosing)) {
				applyStop(buyer);
			}
		}
		finally {
			this.lock.unlock();
		}
		for (Buyer buyer : left) {
			buyer.admitted.complete(false);
		}
		// The visitor done in the queue ends their fast-forward.
		recordSpeed();
		logger.info("Show {}: every seat sold at {} ms of show time, after the bots stopped", this.id, now);
	}

	// The end (6.1, 6.6).

	private void finish() {
		this.ending = true;
		this.botsStopped = true;
		long now = this.clock.nowMs();
		String reason = Objects.requireNonNullElse(this.endReason, "time_cap");
		this.endReason = reason;
		this.lock.lock();
		try {
			if (this.saleEndWallNanos < 0) {
				this.saleEndWallNanos = this.wall.nanos();
				this.saleEndShowMs = now;
			}
			if (this.admittedBeforeStop < 0) {
				this.admittedBeforeStop = this.queue.admitted();
			}
			if (fastForwarding()) {
				endFastForward(now);
			}
		}
		finally {
			this.lock.unlock();
		}
		List<Buyer> everyone;
		this.lock.lock();
		try {
			// Under the lock: a crowd buyer may be joining.
			everyone = List.copyOf(this.buyers.values());
		}
		finally {
			this.lock.unlock();
		}
		everyone.forEach((buyer) -> buyer.admitted.complete(false));
		everyone.forEach((buyer) -> buyer.placed.complete(null));
		this.clock.wakeAll();
		try {
			if (!this.abandoned) {
				recordSpeed();
			}
			awaitThreads();
			SeatSweeper running = this.sweeper;
			if (running != null) {
				running.close();
			}
			if (this.abandoned) {
				this.result.completeExceptionally(new IllegalStateException("Show " + this.id + " was abandoned"));
				return;
			}
			List<Integer> released = new ArrayList<>(this.services.seats().releaseOpenHolds(this.seats, 50));
			boolean settled = awaitPaymentsSettled();
			if (this.abandoned) {
				// The engine stopped while this end waited for payments (M5): nothing more is written.
				this.result.completeExceptionally(new IllegalStateException("Show " + this.id + " was abandoned"));
				return;
			}
			// Again, once the payments are settled: a hold whose payment was open at the first release
			// keeps its seat, and if that payment is then cancelled (the bank never saw it), nothing else
			// frees the seat, the sweeper being closed. Added after M4's review.
			released.addAll(this.services.seats().releaseOpenHolds(this.seats, 50));
			// A show that ends before its doors open (replaced, or the visitor left, M5) sold for no time.
			long durationShowMs = (this.doorsOpenWallNanos < 0) ? 0
					: this.saleEndShowMs - this.settings.queue().doorsOpenAtMs();
			ShowResult checked = this.services.check()
				.run(new ShowCheck.Facts(this.id, this.seats, this.settings, reason, durationWallMs(), durationShowMs,
						(this.visitor != null) ? this.visitor.id : null, settled, this.admittedBeforeStop));
			this.services.store().outcomes(this.id, outcomes());
			this.services.store().end(this.id, this.clock.nowMs(), reason);
			this.services.store().insertResult(this.id, checked.json(), this.services.wallClock().millis());
			if (settled) {
				this.services.openShows().remove(this.id);
			}
			logger.info("Show {} ended ({}): {} seats sold, {} holds released at the end; result {}", this.id, reason,
					checked.fields().get("sold"), released.size(), checked.json());
			this.result.complete(checked);
		}
		catch (Throwable ex) {
			logger.error("Show {}: the end-of-show check failed", this.id, ex);
			this.result.completeExceptionally(ex);
		}
	}

	private void awaitThreads() throws InterruptedException {
		long deadline = System.nanoTime() + THREADS_WAIT.toNanos();
		List<Thread> threads;
		synchronized (this.botThreads) {
			threads = List.copyOf(this.botThreads);
		}
		for (Thread thread : threads) {
			long left = deadline - System.nanoTime();
			if (left <= 0 || !thread.join(Duration.ofNanos(left))) {
				logger.warn("Show {}: a bot thread did not stop within {}", this.id, THREADS_WAIT);
				break;
			}
		}
		while (true) {
			this.lock.lock();
			try {
				boolean busy = false;
				for (Buyer buyer : this.httpBuyers) {
					busy |= buyer.busy > 0;
				}
				if (!busy) {
					break;
				}
			}
			finally {
				this.lock.unlock();
			}
			if (System.nanoTime() > deadline) {
				logger.warn("Show {}: a buyer's request was still running after {}", this.id, THREADS_WAIT);
				break;
			}
			Thread.sleep(20);
		}
	}

	/**
	 * Waits up to 30 s for the reconciler and the callbacks to settle the show's payments (6.6), or until
	 * the engine stops (since M5: a show that ended with a payment open, then the engine stopping, waited
	 * on for the database the stop was closing).
	 */
	private boolean awaitPaymentsSettled() throws InterruptedException {
		long deadline = System.nanoTime() + PAYMENTS_WAIT.toNanos();
		while (!this.abandoned && this.services.check().openPayments(this.id) > 0) {
			if (System.nanoTime() > deadline) {
				return false;
			}
			Thread.sleep(200);
		}
		return !this.abandoned;
	}

	private long durationWallMs() {
		if (this.doorsOpenWallNanos < 0) {
			return 0;
		}
		return TimeUnit.NANOSECONDS.toMillis(this.saleEndWallNanos - this.doorsOpenWallNanos);
	}

	/** Every buyer who joined the queue, with their outcome: as the show left it, or {@code stopped}. */
	private Map<UUID, BuyerOutcome> outcomes() {
		Map<UUID, BuyerOutcome> outcomes = new LinkedHashMap<>();
		this.lock.lock();
		try {
			BuyerOutcome otherwise = (this.botsStop == BotsStop.SOLD_OUT) ? BuyerOutcome.SOLD_OUT : BuyerOutcome.STOPPED;
			for (Buyer buyer : this.buyers.values()) {
				if (buyer.place > 0) {
					outcomes.put(buyer.id, (buyer.outcome != null) ? buyer.outcome : otherwise);
				}
			}
		}
		finally {
			this.lock.unlock();
		}
		return outcomes;
	}

	// Steps, called with the lock held.

	/** The buyers choosing, as the gate counts them: a release running counts as one (see {@link #releasing}). */
	private int gateChoosing() {
		return this.choosing.size() + this.releasing;
	}

	/**
	 * The buyer chooses again, with a new turn (6.3): their hold ran out, or was released, or a pay
	 * request found it gone. Once every seat is sold, the visitor is done ({@code sold_out}) instead
	 * ({@link #applyStop}).
	 */
	private void backToChoosing(Buyer buyer, long now) {
		toTurn(buyer, now);
		applyStop(buyer);
	}

	/**
	 * The bots' stop, for a buyer choosing with nothing of theirs running: a bot leaves ({@code stopped},
	 * or {@code sold_out} once every seat is sold), and so does an HTTP buyer once every seat is sold
	 * ({@code sold_out}); after the 3:00 stop, with seats left, an HTTP buyer stays and goes on choosing.
	 * {@link #stopBots} passes over a buyer whose request is running, and each request ends with this, as
	 * does every way back to choosing. (Added after M4's second review: a bot whose hold failed just
	 * after the 3:00 stop stayed choosing after its thread had ended, and the gate counted it until its
	 * turn ran out; a visitor whose pay request answered {@code hold_expired} after the sell-out got a
	 * new turn in a sold-out hall, which kept the show open.)
	 */
	private void applyStop(Buyer buyer) {
		if (this.botsStop != null && buyer.busy == 0 && buyer.phase == Phase.TURN
				&& (buyer.kind == BuyerKind.BOT || this.allSold)) {
			done(buyer, this.allSold ? BuyerOutcome.SOLD_OUT : BuyerOutcome.STOPPED);
		}
	}

	/**
	 * A new turn. One that starts while the visitor is away starts paused (6.1, M5).
	 */
	private void toTurn(Buyer buyer, long now) {
		buyer.phase = Phase.TURN;
		buyer.holdId = null;
		buyer.seatId = 0;
		buyer.paymentId = null;
		buyer.holdPushed = false;
		buyer.turnEndsAtMs = now + this.settings.timers().turnMs();
		buyer.turnExtensionsLeft = this.settings.timers().extensions();
		buyer.paused = buyer == this.visitor && this.awayAtWallNanos >= 0;
		buyer.turnLeftMs = this.settings.timers().turnMs();
		this.choosing.add(buyer);
	}

	private void done(Buyer buyer, BuyerOutcome outcome) {
		buyer.phase = Phase.DONE;
		buyer.outcome = outcome;
		buyer.paused = false;
		this.choosing.remove(buyer);
		this.holding.remove(buyer);
		if (buyer == this.visitor && fastForwarding()) {
			endFastForward(this.clock.nowMs());
		}
	}

	private boolean fastForwarding() {
		return !this.fastForwards.isEmpty() && this.fastForwards.getLast()[1] == Long.MAX_VALUE;
	}

	private void endFastForward(long now) {
		this.clock.setSpeed(ShowClock.NORMAL_SPEED);
		this.fastForwards.getLast()[1] = now;
	}

	/** Whether a wait from {@code fromMs} to {@code toMs} overlapped a fast-forward (6.2). */
	private boolean overlapsFastForward(long fromMs, long toMs) {
		for (long[] fastForward : this.fastForwards) {
			if (fastForward[0] < toMs && fastForward[1] > fromMs) {
				return true;
			}
		}
		return false;
	}

	private void refuseIfEnding() {
		if (over()) {
			throw new ShowActionRefused("show_ended", "Show " + this.id + " has ended");
		}
	}

	private Buyer buyer(UUID buyerId) {
		Buyer buyer = this.buyers.get(buyerId);
		if (buyer == null) {
			throw new IllegalArgumentException("No buyer " + buyerId + " in show " + this.id);
		}
		return buyer;
	}

	/** An HTTP buyer of this show: the visitor, or one of a crowd's buyers. */
	private Buyer httpBuyer(UUID buyerId) {
		this.lock.lock();
		try {
			Buyer buyer = buyer(buyerId);
			if (!buyer.http()) {
				throw new IllegalArgumentException("Buyer " + buyerId + " of show " + this.id + " is a bot");
			}
			return buyer;
		}
		finally {
			this.lock.unlock();
		}
	}

	private void startBot(Buyer bot) {
		Bot script = new Bot(bot.id, Objects.requireNonNull(bot.plan), this.settings.bots().maxAttempts(), this);
		this.botThreads.add(Thread.ofVirtual().name("bot-" + bot.plan.index() + "-" + this.id).start(script));
	}

}
