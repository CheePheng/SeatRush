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
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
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
 * the visitor's hold as the database has it (a payment captured by a callback or the reconciler makes
 * them done with a ticket; a hold whose time is up and that nothing can buy any more sends them back
 * to choosing), keeps the bots' seat snapshot, stops the bots at sell-out or 3:00 of wall time after
 * the doors opened, and ends the show once the bots have stopped and the visitor is done. Each bot is
 * a virtual thread of its own ({@link Bot}); the visitor's actions come in on the caller's thread
 * (M5: the HTTP requests).
 *
 * <p>Every buyer's step changes under one lock, the show's; nothing calls the database while it
 * holds that lock: what the conductor reads (the seat counts, the visitor's hold) it reads before,
 * and it checks again under the lock that nothing changed meanwhile. Seats and payments go through
 * {@link SeatService} and {@link PaymentService}, the same code for the visitor and the bots. The
 * queue's record goes into {@code buyers}: places and first estimates as buyers join, then each
 * admission, each in a short write of its own (see {@link ShowStore}), which comes before any hold or
 * payment of the buyer's.
 */
public final class LiveShow implements Bot.Stage {

	/** A buyer's step ({@code phase} in the API, Section 5). */
	public enum Phase {

		/** A bot whose arrival time has not come. */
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

	/** The engine's services a show uses. */
	record Services(SeatService seats, PaymentService payments, ShowStore store, ShowCheck check, OpenShows openShows,
			JsonMapper json, Clock wallClock) {
	}

	/** A buyer in the show. Fields other than the finals are guarded by the show's lock. */
	static final class Buyer {

		final UUID id;

		final BuyerKind kind;

		final @Nullable BotPlan plan;

		final long arrivalAtMs;

		final CompletableFuture<Boolean> admitted = new CompletableFuture<>();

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

		@Nullable UUID holdId;

		int seatId;

		long heldUntilMs;

		@Nullable UUID paymentId;

		boolean madePayment;

		/** Actions in progress: the conductor leaves a busy buyer's turn and hold alone. */
		int busy;

		@Nullable BuyerOutcome outcome;

		Buyer(UUID id, BuyerKind kind, @Nullable BotPlan plan, long arrivalAtMs, Phase phase) {
			this.id = id;
			this.kind = kind;
			this.plan = plan;
			this.arrivalAtMs = arrivalAtMs;
			this.phase = phase;
		}

		@Override
		public String toString() {
			return this.kind + " " + this.id;
		}

	}

	/** How often the conductor looks at the show, at most this many ms of show time apart. */
	static final long TICK_MS = 50;

	/** The seat counts are read at least this often (show time), and whenever the gate may admit. */
	static final long COUNTS_EVERY_MS = 250;

	/**
	 * How often the conductor asks how the visitor's hold stands while its payment is open ({@code 202})
	 * and the hold has time left, in show time. Once the hold's time is up it asks at every look.
	 */
	static final long VISITOR_PAYMENT_EVERY_MS = 1_000;

	/** Long before any show time, for "not done yet"; show times are never negative. */
	static final long NEVER = -1_000_000_000_000L;

	/** How long the end waits for its bots and the visitor's requests, and for the show's payments. */
	static final Duration THREADS_WAIT = Duration.ofSeconds(60);

	static final Duration PAYMENTS_WAIT = Duration.ofSeconds(30);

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

	private final Map<UUID, Buyer> buyers = new HashMap<>();

	private final Buyer visitor;

	/** Bots that arrive after the doors open, by arrival time. */
	private final List<Buyer> arrivals = new ArrayList<>();

	private int nextArrival;

	private final ShowQueue<Buyer> queue;

	private final Set<Buyer> choosing = new HashSet<>();

	private final Set<Buyer> holding = new HashSet<>();

	/**
	 * The visitor's releases running now. The gate counts each as a buyer choosing: the seat a release
	 * frees can be in the counts before its buyer is back to choosing. Guarded by the lock.
	 */
	private int releasing;

	private final SplittableRandom shuffleRandom;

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

	// Guarded by lock, or used by the conductor alone. NEVER, not Long.MIN_VALUE: now - NEVER must not overflow.
	private long snapshotAtMs = NEVER;

	private long countsAtMs = NEVER;

	private long visitorPaymentAtMs = NEVER;

	private @Nullable BotsStop botsStop;

	/**
	 * Every seat is sold, as the conductor read the counts: at the sell-out, or after the bots stopped at
	 * 3:00 (a payment still running then can sell the last seats). A sold seat stays sold, so it stays
	 * true. Guarded by the lock.
	 */
	private boolean allSold;

	private @Nullable String endReason;

	private long doorsOpenWallNanos = -1;

	private long saleEndWallNanos = -1;

	private long saleEndShowMs = -1;

	/** Admissions made before the bots stopped (or the show ended): every buyer never admitted waited through them. */
	private int admittedBeforeStop = -1;

	private @Nullable SeatSweeper sweeper;

	private @Nullable Thread conductor;

	LiveShow(UUID id, long seed, UUID visitorId, List<UUID> botIds, ShowSettings settings, ShowClock clock,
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
		this.counts = new SeatCounts(seats.hall().seatCount(), 0, 0);
		ShowSettings.Queue queueSettings = settings.queue();
		this.queue = new ShowQueue<>(queueSettings.doorsOpenAtMs(), queueSettings.gateRatePerSec(),
				queueSettings.choosingCap(), queueSettings.estimateWindowMs(), queueSettings.estimateMinHistoryMs());
		SplittableRandom root = new SplittableRandom(seed);
		this.shuffleRandom = root.split();
		List<BotPlan> plans = BotPlan.plans(root.split(), settings);
		if (plans.size() != botIds.size()) {
			throw new IllegalArgumentException(plans.size() + " plans for " + botIds.size() + " bots");
		}
		this.visitor = new Buyer(visitorId, BuyerKind.VISITOR, null, 0, Phase.DOORS);
		this.buyers.put(visitorId, this.visitor);
		this.queue.enterWaitingRoom(this.visitor);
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

	public UUID visitorId() {
		return this.visitor.id;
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

	/** Whether the show is ending or has ended. */
	public boolean ending() {
		return this.ending;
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

	// The visitor's actions (M5 maps them to the API).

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
			return new BuyerView(this.id, buyerId, buyer.phase.apiName(), now, this.clock.speed(), buyer.place, ahead,
					behind, (estimate != null) ? estimate.estimateMs() : null,
					(estimate != null) ? estimate.basis().apiName() : null, (first != null) ? first.estimateMs() : null,
					(first != null) ? first.basis().apiName() : null,
					(buyer.phase == Phase.TURN) ? buyer.turnEndsAtMs : null, buyer.turnExtensionsLeft, buyer.holdId,
					buyer.seatId, (buyer.holdId != null) ? buyer.heldUntilMs : null, buyer.paymentId,
					(buyer.outcome != null) ? buyer.outcome.dbName() : null, this.queue.waiting(), this.choosing.size(),
					(rate != null) ? rate.ratePerSec() : 0, seen.free(), seen.held(), seen.sold(), likelySoldOut,
					this.botAttemptsOnYourSeat.sum());
		}
		finally {
			this.lock.unlock();
		}
	}

	/**
	 * Skip the wait (6.2): show time runs 8 times faster until the visitor's turn. The order, the
	 * places and the show-time waits do not change.
	 * @throws ShowActionRefused {@code not_in_queue} unless the visitor waits in the queue
	 */
	public int skip() {
		boolean started = false;
		this.lock.lock();
		try {
			refuseIfEnding();
			if (this.visitor.phase != Phase.QUEUE) {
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

	/**
	 * Adds a turn's length to the visitor's turn, up to the extensions allowed (D19).
	 * @return the turn's new end, in show time
	 */
	public long extendTurn() {
		this.lock.lock();
		try {
			refuseIfEnding();
			long now = this.clock.nowMs();
			if (this.visitor.phase != Phase.TURN || now >= this.visitor.turnEndsAtMs) {
				throw new ShowActionRefused("not_your_turn", "The visitor has no turn running");
			}
			if (this.visitor.turnExtensionsLeft <= 0) {
				throw new ShowActionRefused("no_extensions_left", "The turn has used its extensions");
			}
			this.visitor.turnEndsAtMs += this.settings.timers().turnMs();
			this.visitor.turnExtensionsLeft--;
			return this.visitor.turnEndsAtMs;
		}
		finally {
			this.lock.unlock();
		}
	}

	/** The visitor holds a seat ({@code fallback}: the suggested seat's button, 6.3). */
	public HoldOutcome hold(int seatId, boolean fallback) {
		return hold(this.visitor, seatId, fallback);
	}

	/** The suggested seat: the best free seat now (6.3). */
	public int suggestedSeat() {
		return this.services.seats().bestFreeSeat(this.seats).orElse(-1);
	}

	public ExtendOutcome extendHold(UUID holdId) {
		begin(this.visitor, false);
		ExtendOutcome outcome = null;
		try {
			outcome = this.services.seats().extend(this.seats, this.visitor.id, holdId);
			return outcome;
		}
		finally {
			this.lock.lock();
			try {
				this.visitor.busy--;
				if (outcome instanceof ExtendOutcome.Extended extended && holdId.equals(this.visitor.holdId)) {
					this.visitor.heldUntilMs = extended.heldUntilMs();
				}
				applyStop(this.visitor);
			}
			finally {
				this.lock.unlock();
			}
		}
	}

	/**
	 * The visitor lets their seat go ("Pick a different seat"), and chooses again with a new turn. While
	 * it runs, the gate counts the visitor as choosing ({@link #releasing}).
	 */
	public ReleaseOutcome release(UUID holdId) {
		begin(this.visitor, true);
		ReleaseOutcome outcome = null;
		try {
			outcome = this.services.seats().release(this.seats, this.visitor.id, holdId);
			return outcome;
		}
		finally {
			this.lock.lock();
			try {
				this.visitor.busy--;
				this.releasing--;
				if (outcome instanceof ReleaseOutcome.Released && holdId.equals(this.visitor.holdId)
						&& (this.visitor.phase == Phase.HELD || this.visitor.phase == Phase.PAYING)) {
					this.holding.remove(this.visitor);
					backToChoosing(this.visitor, this.clock.nowMs());
				}
				applyStop(this.visitor);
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
		return pay(this.visitor, idempotencyKey, holdId, amountCoins, false);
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
			if (this.visitor.id.equals(lost.seenHolder())) {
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

	// Holds and payments, for the visitor and the bots alike.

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
			boolean choosing = buyer.phase == Phase.TURN && this.clock.nowMs() < buyer.turnEndsAtMs;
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
			outcome = this.services.seats().hold(this.seats, buyer.id, seatId, fallback);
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
					buyer.holdId = held.holdId();
					buyer.seatId = held.seatId();
					buyer.heldUntilMs = held.heldUntilMs();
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
			// The visitor's first payment in the show is staged; a bot's as its plan says (6.4).
			staged = (buyer.kind == BuyerKind.VISITOR) ? !buyer.madePayment : botStaged;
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

	/** The buyer's step after a pay request's answer. Called with the lock held. */
	private void afterPayment(Buyer buyer, UUID holdId, int status, @Nullable JsonNode body) {
		String paymentId = text(body, "paymentId");
		if (paymentId != null) {
			buyer.madePayment = true;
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
			this.holding.remove(buyer);
			if (buyer.kind == BuyerKind.VISITOR) {
				backToChoosing(buyer, this.clock.nowMs());
			}
			else {
				done(buyer, BuyerOutcome.HOLD_LOST);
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
	 * admission assumes. A bot's thread waits for the write before it starts; the visitor sees their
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
	 * Marks an action of the visitor's as started; refused once the show ends.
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

	// The conductor.

	private void conduct() {
		try {
			if (this.clock.awaitShowTime(this.settings.queue().doorsOpenAtMs(), () -> this.ending)) {
				openDoors();
				while (!this.ending) {
					long now = this.clock.nowMs();
					String end = tick(now);
					if (end != null) {
						this.endReason = end;
						break;
					}
					if (!this.clock.awaitShowTime(nextLook(now), () -> this.ending)) {
						break;
					}
				}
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
		ShowStore.PlacedRow visitorRow = null;
		this.lock.lock();
		try {
			this.doorsOpenWallNanos = this.wall.nanos();
			for (ShowQueue.Placed<Buyer> placed : this.queue.openDoors(this.shuffleRandom)) {
				Buyer buyer = placed.buyer();
				ShowStore.PlacedRow row = join(buyer, placed.place(), now, placed.place() - 1);
				if (buyer == this.visitor) {
					visitorRow = row;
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
		if (visitorRow != null) {
			this.services.store().place(this.id, this.visitor.id, visitorRow.place(), visitorRow.firstEstimateMs(),
					visitorRow.estimateBasis());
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
	 * One look at the show: arrivals, turns that ran out, the visitor's hold, the seat counts, the
	 * bots' stop, the gate, the snapshot, the speed's record, the end.
	 * @return the end reason, if the show ends now
	 */
	private @Nullable String tick(long now) {
		List<ShowStore.PlacedRow> joined = new ArrayList<>();
		List<Buyer> arrived = new ArrayList<>();
		this.lock.lock();
		try {
			while (!this.botsStopped && this.nextArrival < this.arrivals.size()
					&& this.arrivals.get(this.nextArrival).arrivalAtMs <= now) {
				Buyer bot = this.arrivals.get(this.nextArrival++);
				ShowQueue.Placed<Buyer> placed = this.queue.arrive(bot);
				joined.add(join(bot, placed.place(), now, this.queue.waiting() - 1));
				arrived.add(bot);
			}
			for (Buyer buyer : List.copyOf(this.choosing)) {
				if (buyer.busy == 0 && now >= buyer.turnEndsAtMs) {
					done(buyer, BuyerOutcome.TURN_LOST);
				}
			}
		}
		finally {
			this.lock.unlock();
		}
		this.services.store().insertPlaced(this.id, joined);
		arrived.forEach(this::startBot);
		// Before the gate counts the buyers choosing: the visitor may go back to choosing now. A bot's
		// own thread learns what became of its hold from its payment's answer.
		checkVisitorHold(now);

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
			if (stopped != null && this.visitor.phase == Phase.DONE) {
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
	 * second review, whose {@code ReviewGateFreeSeatsTests} shows it).
	 * @param choosingBeforeRead {@link #gateChoosing()} just before the counts were read
	 */
	private void admit(long now, int choosingBeforeRead) {
		ShowQueue.Admission<Buyer> admission;
		SeatCounts seen = this.counts;
		this.lock.lock();
		try {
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
		// its row for their foreign keys, wait for this (a bot's thread, and the visitor's hold or pay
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

	/**
	 * The visitor's hold, as the database has it (6.1, 6.3, 6.4). Its time running out does not end it:
	 * until its seat is swept or taken, a payment open for it can still buy the seat ({@code settle()},
	 * 6.4 step 3), and on the callback and reconciler paths nothing tells the show. So once the hold's
	 * time is up the conductor asks at every look, and sends the visitor back to choosing with a new turn
	 * only when nothing can buy the seat with the hold any more (its seat swept, taken or released, or
	 * no payment open for it); a seat sold with the hold, then or before, makes the visitor done with a
	 * ticket. While the hold has time left and its payment is open ({@code paying}), it asks once a
	 * second of show time, for a callback or the reconciler capturing the payment. Added after M4's
	 * review: the conductor sent the visitor back to choosing as soon as the hold's time was up, before
	 * it looked at the payment, so a payment captured in the second before (or until the sweep after)
	 * left a visitor with a ticket choosing a seat again.
	 */
	private void checkVisitorHold(long now) {
		UUID holdId;
		int seatId;
		boolean timeUp;
		this.lock.lock();
		try {
			Buyer buyer = this.visitor;
			if ((buyer.phase != Phase.HELD && buyer.phase != Phase.PAYING) || buyer.busy > 0 || buyer.holdId == null) {
				return;
			}
			timeUp = now >= buyer.heldUntilMs;
			if (!timeUp) {
				if (buyer.phase != Phase.PAYING || now - this.visitorPaymentAtMs < VISITOR_PAYMENT_EVERY_MS) {
					return;
				}
				this.visitorPaymentAtMs = now;
			}
			holdId = buyer.holdId;
			seatId = buyer.seatId;
		}
		finally {
			this.lock.unlock();
		}
		HoldStanding standing = this.services.seats().holdStanding(this.seats, seatId, holdId);
		this.lock.lock();
		try {
			Buyer buyer = this.visitor;
			// A request of the visitor's that came meanwhile says for itself what became of the hold.
			if (!holdId.equals(buyer.holdId) || buyer.busy > 0
					|| (buyer.phase != Phase.HELD && buyer.phase != Phase.PAYING)) {
				return;
			}
			if (standing == HoldStanding.SOLD) {
				done(buyer, BuyerOutcome.TICKET);
			}
			else if (timeUp && (standing == HoldStanding.HELD || standing == HoldStanding.GONE)) {
				this.holding.remove(buyer);
				backToChoosing(buyer, now);
			}
		}
		finally {
			this.lock.unlock();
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
	 * After they stopped at 3:00, only the visitor can still be queued or choosing, and no seat will be
	 * free for them again: they are done ({@code sold_out}), as at a sell-out. Added after M4's second
	 * review: a bot's payment still running at the 3:00 stop could sell the last seats, and a visitor
	 * still in the queue then waited, the gate never admitting them, until the show's 30-minute ceiling.
	 */
	private void soldOut(long now) {
		if (!this.botsStopped) {
			stopBots(BotsStop.SOLD_OUT, now);
			return;
		}
		boolean left = false;
		this.lock.lock();
		try {
			// botsStop, not botsStopped: an engine that stops sets the flag alone (abandon).
			if (this.allSold || this.botsStop == null) {
				return;
			}
			this.allSold = true;
			if (this.visitor.phase == Phase.QUEUE) {
				this.queue.leave((buyer) -> buyer == this.visitor);
				done(this.visitor, BuyerOutcome.SOLD_OUT);
				left = true;
			}
			for (Buyer buyer : List.copyOf(this.choosing)) {
				applyStop(buyer);
			}
		}
		finally {
			this.lock.unlock();
		}
		if (left) {
			this.visitor.admitted.complete(false);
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
		this.buyers.values().forEach((buyer) -> buyer.admitted.complete(false));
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
			// Again, once the payments are settled: a hold whose payment was open at the first release
			// keeps its seat, and if that payment is then cancelled (the bank never saw it), nothing else
			// frees the seat, the sweeper being closed. Added after M4's review.
			released.addAll(this.services.seats().releaseOpenHolds(this.seats, 50));
			ShowResult checked = this.services.check()
				.run(new ShowCheck.Facts(this.id, this.seats, this.settings, reason, durationWallMs(),
						this.saleEndShowMs - this.settings.queue().doorsOpenAtMs(), this.visitor.id, settled,
						this.admittedBeforeStop));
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
				if (this.visitor.busy == 0) {
					break;
				}
			}
			finally {
				this.lock.unlock();
			}
			if (System.nanoTime() > deadline) {
				logger.warn("Show {}: a visitor's request was still running after {}", this.id, THREADS_WAIT);
				break;
			}
			Thread.sleep(20);
		}
	}

	/** Waits up to 30 s for the reconciler and the callbacks to settle the show's payments (6.6). */
	private boolean awaitPaymentsSettled() throws InterruptedException {
		long deadline = System.nanoTime() + PAYMENTS_WAIT.toNanos();
		while (this.services.check().openPayments(this.id) > 0) {
			if (System.nanoTime() > deadline) {
				return false;
			}
			Thread.sleep(200);
		}
		return true;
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
	 * or {@code sold_out} once every seat is sold), and so does the visitor once every seat is sold
	 * ({@code sold_out}); after the 3:00 stop, with seats left, the visitor stays and goes on choosing.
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

	private void toTurn(Buyer buyer, long now) {
		buyer.phase = Phase.TURN;
		buyer.holdId = null;
		buyer.seatId = 0;
		buyer.paymentId = null;
		buyer.turnEndsAtMs = now + this.settings.timers().turnMs();
		buyer.turnExtensionsLeft = this.settings.timers().extensions();
		this.choosing.add(buyer);
	}

	private void done(Buyer buyer, BuyerOutcome outcome) {
		buyer.phase = Phase.DONE;
		buyer.outcome = outcome;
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
		if (this.ending) {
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

	private void startBot(Buyer bot) {
		Bot script = new Bot(bot.id, Objects.requireNonNull(bot.plan), this.settings.bots().maxAttempts(), this);
		this.botThreads.add(Thread.ofVirtual().name("bot-" + bot.plan.index() + "-" + this.id).start(script));
	}

}
