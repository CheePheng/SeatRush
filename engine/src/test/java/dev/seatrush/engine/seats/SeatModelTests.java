package dev.seatrush.engine.seats;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.bank.PretendBankOutbox;
import dev.seatrush.engine.payments.BankCallback;
import dev.seatrush.engine.payments.CallbackResult;
import dev.seatrush.engine.payments.FaultyBank;
import dev.seatrush.engine.payments.MoneyCheck;
import dev.seatrush.engine.payments.MoneyCheckResult;
import dev.seatrush.engine.payments.MutableClock;
import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.payments.PaymentReconciler;
import dev.seatrush.engine.payments.PaymentRequest;
import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.payments.PaymentSettings;
import dev.seatrush.engine.payments.PaymentTest;
import dev.seatrush.engine.seats.TestShows.TestShow;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * The seeded randomized model test (ARCHITECTURE.md D29, Section 12): random sequences of holds
 * (some with the fallback), extensions, releases, the passing of show time, sweeps, sales and
 * suggested-seat reads, run on PostgreSQL and on a small model ({@link SeatModel}). After every
 * step, the answer, every seat row, the tickets, the show's new seat changes and the counters must
 * match the model.
 *
 * <p>Since M4 (from M3's review) a second run of sequences also pays through
 * {@code PaymentService}: pay steps (some with the bank's answer lost after it charged, some dropped
 * before it), retries with a key used before, callbacks (one copy of one of the bank's events at a
 * time, the first or the second copy) and reconciler runs (after the wall clock moves on 0, 21, 31
 * or 61 s). The model ({@link PaymentModel}) then also says every payment's state, the bank's
 * ledger and its events. Those sequences run one at a time, since the wall clock and the reconciler
 * serve every show; at the end of each, the jobs settle what is left, and the money and seat checks
 * must be clean.
 *
 * <p>Each sequence has its own show (one row of 5 seats, 3 buyers, a show clock moved by hand), so
 * the seat-only sequences run 8 at a time. A run prints its master seed; a failure, a disagreement
 * with the model or a step that threw, names the sequence's seed and lists its steps.
 * {@code -Dseatrush.seed=N} runs sequence N alone and prints its steps (with
 * {@code -Dtest=SeatModelTests#...} picking the seat-only or the paying run).
 */
@PaymentTest
class SeatModelTests {

	static final int SEQUENCES = 1_000;

	static final int PAYING_SEQUENCES = 300;

	static final int STEPS = 30;

	static final Hall HALL = new Hall(1, 5);

	static final int BUYERS = 3;

	/** The show's hold length, with 2 extensions instead of 10, so that sequences reach the limit. */
	static final SeatSettings SETTINGS = new SeatSettings(120_000, 2, 1_000);

	static final int PRICE = 48;

	/** How far a reconcile step moves the wall clock: none, past the recheck, past the void, both again. */
	static final long[] RECONCILE_ADVANCES = { 0, 21_000, 31_000, 61_000 };

	@Autowired
	private ShowStore shows;

	@Autowired
	private SeatService seats;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private TransactionTemplate transactions;

	@Autowired
	private PaymentService payments;

	@Autowired
	private PaymentReconciler reconciler;

	@Autowired
	private PretendBankOutbox outbox;

	@Autowired
	private MutableClock clock;

	@Autowired
	private FaultyBank bank;

	@Autowired
	private MoneyCheck moneyCheck;

	@Autowired
	private SeatCheck seatCheck;

	@Autowired
	private PaymentSettings paymentSettings;

	@Autowired
	private JsonMapper json;

	@AfterEach
	void switchFaultsOff() {
		this.bank.reset();
	}

	@Test
	void randomSequencesOfSeatStepsMatchTheModel() throws Exception {
		Long only = Long.getLong("seatrush.seed");
		if (only != null) {
			List<String> steps = new Sequence(only, this.seats, false).run();
			System.out.println("model: sequence seed " + only + " (-Dseatrush.seed), " + steps.size()
					+ " steps, each matched the model:");
			steps.forEach((step) -> System.out.println("  " + step));
			return;
		}
		long master = new SplittableRandom().nextLong();
		System.out.println("model: master seed " + master + ", " + SEQUENCES + " sequences of " + STEPS + " steps");
		SplittableRandom seeds = new SplittableRandom(master);
		List<Long> sequenceSeeds = new ArrayList<>(SEQUENCES);
		for (int i = 0; i < SEQUENCES; i++) {
			sequenceSeeds.add(seeds.nextLong());
		}
		ExecutorService pool = Executors.newFixedThreadPool(8);
		long steps = 0;
		AssertionError first = null;
		try {
			List<Future<List<String>>> runs = new ArrayList<>(SEQUENCES);
			for (long seed : sequenceSeeds) {
				runs.add(pool.submit(() -> new Sequence(seed, this.seats, false).run()));
			}
			for (int i = 0; i < SEQUENCES; i++) {
				try {
					steps += runs.get(i).get().size();
				}
				catch (ExecutionException ex) {
					if (first == null) {
						// run() names its seed whatever fails in it; only setting up its show is outside.
						first = (ex.getCause() instanceof SequenceFailure failed) ? failed
								: new SequenceFailure(sequenceSeeds.get(i),
										"its show could not be set up: " + ex.getCause(), List.of(), ex.getCause());
					}
				}
			}
		}
		finally {
			pool.shutdownNow();
		}
		if (first != null) {
			throw first;
		}
		System.out.println("model: " + SEQUENCES + " sequences, " + steps
				+ " steps, every step matched the model; -Dseatrush.seed=<seed> reruns one sequence");
	}

	/**
	 * Sequences that also pay, retry, take callbacks and run the reconciler (from M3's review), one
	 * at a time. Each prints nothing unless it fails; the run prints how many steps of each kind ran.
	 */
	@Test
	void randomSequencesWithPaymentsCallbacksAndTheReconcilerMatchTheModel() {
		Long only = Long.getLong("seatrush.seed");
		if (only != null) {
			Sequence sequence = new Sequence(only, this.seats, true);
			List<String> steps = sequence.run();
			System.out.println("model with payments: sequence seed " + only + " (-Dseatrush.seed), " + steps.size()
					+ " steps, each matched the model:");
			steps.forEach((step) -> System.out.println("  " + step));
			return;
		}
		long master = new SplittableRandom().nextLong();
		System.out.println("model with payments: master seed " + master + ", " + PAYING_SEQUENCES + " sequences of "
				+ STEPS + " steps, one at a time");
		SplittableRandom seeds = new SplittableRandom(master);
		Map<String, Long> kinds = new TreeMap<>();
		long started = System.nanoTime();
		for (int i = 0; i < PAYING_SEQUENCES; i++) {
			long seed = seeds.nextLong();
			Sequence sequence;
			try {
				sequence = new Sequence(seed, this.seats, true);
			}
			catch (RuntimeException ex) {
				throw new SequenceFailure(seed, "its show could not be set up: " + ex, List.of(), ex);
			}
			sequence.run();
			sequence.kinds.forEach((kind, count) -> kinds.merge(kind, count, Long::sum));
		}
		System.out.println("model with payments: " + PAYING_SEQUENCES + " sequences, every step matched the model, "
				+ "and each ended with clean money and seat checks; steps by kind " + kinds + "; "
				+ TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + " ms");
		assertThat(kinds).containsKeys("pay", "retry", "callback", "reconcile");
	}

	/**
	 * The paying sequence that M6's fourth review found (seed -8961474259475973461): at its step 14 one
	 * reconciler run sells two seats, and the engine sold seat 1, then seat 3, where the model sold seat
	 * 3, then seat 1. Both orders are right (the reconcile step's check says why), so the sequence must
	 * match the model on every run. With the changes compared in stream order it failed on every run of
	 * it (the review's two, then the first of the fix); the review counted 1 failed random paying run in
	 * 23.
	 */
	@Test
	void aPayingSequenceWhoseReconcilerSellsTwoSeatsInOneRunMatchesTheModel() {
		List<String> steps = new Sequence(-8961474259475973461L, this.seats, true).run();
		assertThat(steps).contains("step 14 at 0 ms: wall clock +31000 ms, then the reconciler -> ok");
	}

	/**
	 * A sequence in which the engine throws instead of answering (a constraint the sale step does
	 * not translate, a deadlock, a CHECK refusal) fails like a disagreement with the model: with its
	 * seed, so that {@code -Dseatrush.seed} reruns it, and its steps, the one that threw included.
	 * The master seed cannot be given back, so a failure without its sequence's seed could not be
	 * rerun (review of M2). Here every step that reaches the engine throws.
	 */
	@Test
	void aSequenceInWhichTheEngineThrowsNamesItsSeedAndItsSteps() {
		SeatService throwing = new SeatService(this.jdbc, this.transactions) {

			@Override
			public HoldOutcome hold(ShowSeats show, UUID buyerId, int seatId, boolean fallback) {
				throw planted();
			}

			@Override
			public ExtendOutcome extend(ShowSeats show, UUID buyerId, UUID holdId) {
				throw planted();
			}

			@Override
			public ReleaseOutcome release(ShowSeats show, UUID buyerId, UUID holdId) {
				throw planted();
			}

			@Override
			public List<Integer> sweep(ShowSeats show) {
				throw planted();
			}

			@Override
			public Sale sell(ShowSeats show, UUID holdId, int seatId, UUID buyerId, UUID paymentId) {
				throw planted();
			}

			@Override
			public OptionalInt bestFreeSeat(ShowSeats show) {
				throw planted();
			}

		};
		long seed = 42;
		assertThatExceptionOfType(AssertionError.class).isThrownBy(() -> new Sequence(seed, throwing, false).run())
			.satisfies((failure) -> System.out.println("model: a planted failure reads: " + failure.getMessage()))
			.withMessageStartingWith("Sequence seed 42 (rerun it with -Dseatrush.seed=42), step ")
			.withMessageContaining(" -> threw java.lang.IllegalStateException: planted")
			.withCauseInstanceOf(IllegalStateException.class);
	}

	private static IllegalStateException planted() {
		return new IllegalStateException("planted: the engine threw instead of answering");
	}

	/** A hold a buyer was given: its id and seat. */
	private record GivenHold(UUID holdId, int seatId) {
	}

	/** A key a buyer used, and the hold it paid for. */
	private record UsedKey(String key, UUID holdId) {
	}

	/**
	 * A sequence that failed, whatever failed in it: the engine and the model disagreed, or a step
	 * threw. The message names the sequence's seed, so that {@code -Dseatrush.seed} reruns it, says
	 * what failed, and lists the steps up to the failure.
	 */
	static final class SequenceFailure extends AssertionError {

		SequenceFailure(long seed, String what, List<String> steps, @Nullable Throwable cause) {
			super("Sequence seed " + seed + " (rerun it with -Dseatrush.seed=" + seed + "), " + what + "\nSteps:\n  "
					+ String.join("\n  ", steps), cause);
		}

	}

	/** One sequence: its own show, model and seeded steps. */
	private final class Sequence {

		private final long seed;

		private final SeatService service;

		private final boolean withPayments;

		private final SplittableRandom random;

		private final ManualWallClock wall = new ManualWallClock();

		private final TestShow show;

		private final SeatModel model = new SeatModel(HALL, SETTINGS);

		private final @Nullable PaymentModel paymentModel;

		private final Map<UUID, List<GivenHold>> given = new HashMap<>();

		private final Map<UUID, List<UsedKey>> keys = new HashMap<>();

		private final List<UUID> payments = new ArrayList<>();

		private final List<String> steps = new ArrayList<>();

		/** Steps run, by kind (the paying sequences). */
		final Map<String, Long> kinds = new TreeMap<>();

		private long cursor;

		Sequence(long seed, SeatService service, boolean withPayments) {
			this.seed = seed;
			this.service = service;
			this.withPayments = withPayments;
			this.random = new SplittableRandom(seed);
			this.show = TestShows.create(SeatModelTests.this.shows, service, HALL, new ShowClock(this.wall), SETTINGS,
					BUYERS);
			this.paymentModel = withPayments ? new PaymentModel(this.model, SeatModelTests.this.paymentSettings, HALL,
					SeatModelTests.this.clock.millis()) : null;
		}

		/** Runs the steps. Whatever fails, the failure names the seed (a {@link SequenceFailure}). */
		List<String> run() {
			int step = 0;
			try {
				for (step = 1; step <= STEPS; step++) {
					step(step);
				}
				checkTickets(STEPS);
				if (this.withPayments) {
					step = STEPS + 1;
					settleAndCheck();
				}
				return this.steps;
			}
			catch (SequenceFailure ex) {
				throw ex;
			}
			catch (RuntimeException | Error ex) {
				// Outside a step's action: reading the rows back, or the checks after the last step.
				String where = (step <= STEPS) ? "step " + step : "the checks after the last step";
				throw new SequenceFailure(this.seed, where + " threw " + ex, this.steps, ex);
			}
			finally {
				SeatModelTests.this.bank.reset();
			}
		}

		private void step(int step) {
			SeatService seats = this.service;
			ShowSeats showSeats = this.show.seats();
			long now = showSeats.clock().nowMs();
			int buyerIndex = this.random.nextInt(BUYERS);
			UUID buyer = this.show.buyer(buyerIndex);
			String who = "buyer " + buyerIndex;
			int roll = this.random.nextInt(100);
			String kind = this.withPayments ? payingKind(roll) : seatKind(roll);
			// Replaced by the step's description before the step does anything.
			String what = "step of kind " + kind;
			Object expected;
			Object actual;
			try {
				switch (kind) {
					case "hold" -> {
						int seat = 1 + this.random.nextInt(HALL.seatCount());
						boolean fallback = this.random.nextInt(4) == 0;
						what = who + " holds seat " + seat + (fallback ? " with the fallback" : "");
						HoldOutcome outcome = seats.hold(showSeats, buyer, seat, fallback);
						UUID holdId = (outcome instanceof HoldOutcome.Held held) ? held.holdId() : UUID.randomUUID();
						expected = this.model.hold(buyer, seat, fallback, now, holdId);
						actual = outcome;
						if (outcome instanceof HoldOutcome.Held held) {
							this.given.computeIfAbsent(buyer, (key) -> new ArrayList<>())
								.add(new GivenHold(held.holdId(), held.seatId()));
						}
					}
					case "extend" -> {
						UUID holdId = anyHold(buyer);
						what = who + " extends " + describe(holdId);
						actual = seats.extend(showSeats, buyer, holdId);
						expected = this.model.extend(buyer, holdId, now);
					}
					case "release" -> {
						UUID holdId = anyHold(buyer);
						what = who + " releases " + describe(holdId);
						actual = seats.release(showSeats, buyer, holdId);
						expected = (this.paymentModel != null && this.model.holds(buyer, holdId)
								&& this.paymentModel.paymentInProgress(holdId)) ? new ReleaseOutcome.PaymentInProgress()
										: this.model.release(buyer, holdId, now);
					}
					case "sale" -> {
						GivenHold hold = ownHold(buyer);
						boolean reuse = !this.payments.isEmpty() && !this.model.hasTicket(buyer)
								&& this.random.nextInt(10) == 0;
						UUID payment = reuse ? this.payments.get(this.random.nextInt(this.payments.size()))
								: UUID.randomUUID();
						if (!reuse) {
							// Since V3 a ticket refers to its payment: a stand-in for the sale.
							TestShows.standInPayment(SeatModelTests.this.jdbc, payment, this.show.id(), buyer,
									hold.holdId(), hold.seatId());
						}
						what = who + " pays for seat " + hold.seatId() + " with " + describe(hold.holdId())
								+ (reuse ? " and a payment that already has a ticket" : "");
						actual = sell(showSeats, hold, buyer, payment);
						expected = this.model.sell(hold.holdId(), hold.seatId(), buyer, payment, now);
						if (actual instanceof SeatModel.Ticket) {
							this.payments.add(payment);
						}
					}
					case "time" -> {
						int range = this.random.nextInt(10);
						long ms = (range < 5) ? this.random.nextLong(5_001)
								: (range < 8) ? 5_000 + this.random.nextLong(55_001)
										: 60_000 + this.random.nextLong(70_001);
						what = "show time +" + ms + " ms";
						this.wall.advanceMs(ms);
						actual = "ok";
						expected = "ok";
					}
					case "sweep" -> {
						what = "sweep";
						actual = seats.sweep(showSeats);
						expected = this.model.sweep(now);
					}
					case "best" -> {
						what = "best free seat";
						OptionalInt best = seats.bestFreeSeat(showSeats);
						actual = best.isPresent() ? best.getAsInt() : "none";
						Integer modelBest = this.model.bestFreeSeat(now);
						expected = (modelBest != null) ? modelBest : "none";
					}
					case "pay", "retry" -> {
						PaymentModel.Fault fault = fault(kind);
						List<UsedKey> used = this.keys.getOrDefault(buyer, List.of());
						UsedKey key;
						if (kind.equals("retry") && !used.isEmpty()) {
							key = used.get(this.random.nextInt(used.size()));
						}
						else {
							kind = "pay";
							key = new UsedKey(UUID.randomUUID().toString(), ownHold(buyer).holdId());
							this.keys.computeIfAbsent(buyer, (k) -> new ArrayList<>()).add(key);
						}
						what = who + (kind.equals("retry") ? " retries the key of a payment for " : " pays for ")
								+ describe(key.holdId()) + ((fault == PaymentModel.Fault.NONE) ? ""
										: (fault == PaymentModel.Fault.ANSWER_LOST) ? ", the answer lost"
												: ", the call dropped");
						switch (fault) {
							case ANSWER_LOST -> SeatModelTests.this.bank.loseNextChargeAnswerOf(buyer);
							case DROPPED -> SeatModelTests.this.bank.dropNextChargeOf(buyer);
							case NONE -> {
							}
						}
						PaymentAnswer answer = SeatModelTests.this.payments.pay(showSeats, buyer, key.key(),
								new PaymentRequest(key.holdId(), PRICE), false);
						SeatModelTests.this.bank.reset();
						Iterator<UUID> made = newPayments().iterator();
						actual = answer(answer);
						expected = Objects.requireNonNull(this.paymentModel)
							.pay(key.key(), buyer, key.holdId(), now, fault,
									() -> made.hasNext() ? made.next() : UUID.randomUUID());
					}
					case "callback" -> {
						PaymentModel model = Objects.requireNonNull(this.paymentModel);
						List<PaymentModel.Event> pending = model.pendingEvents();
						if (pending.isEmpty()) {
							what = "a callback, but the bank has no copy to send";
							actual = "none";
							expected = "none";
						}
						else {
							PaymentModel.Event event = pending.get(this.random.nextInt(pending.size()));
							what = "the bank's " + event.kind + " for " + describePayment(event.key) + ", copy "
									+ (event.copiesSent + 1);
							actual = deliver(event);
							expected = "recorded " + model.deliver(event, now);
						}
					}
					case "reconcile" -> {
						long advance = RECONCILE_ADVANCES[this.random.nextInt(RECONCILE_ADVANCES.length)];
						what = "wall clock +" + advance + " ms, then the reconciler";
						SeatModelTests.this.clock.advance(Duration.ofMillis(advance));
						while (!SeatModelTests.this.reconciler.reconcileOnce().isEmpty()) {
							// Every payment that is due, of every show, once.
						}
						Objects.requireNonNull(this.paymentModel).reconcile(advance, now);
						actual = "ok";
						expected = "ok";
					}
					default -> throw new IllegalStateException("No step " + kind);
				}
			}
			catch (RuntimeException | Error ex) {
				// The engine (or the model) threw instead of answering.
				this.steps.add("step " + step + " at " + now + " ms: " + what + " -> threw " + ex);
				throw new SequenceFailure(this.seed, "step " + step + " threw " + ex, this.steps, ex);
			}
			this.kinds.merge(kind, 1L, Long::sum);
			this.steps.add("step " + step + " at " + now + " ms: " + what + " -> " + actual);
			check(step, "the answer", expected, actual);
			check(step, "the seats", this.model.rows(), TestShows.seats(SeatModelTests.this.jdbc, this.show.id()));
			List<SeatModel.Change> changes = showSeats.changes()
				.since(this.cursor)
				.stream()
				.map((change) -> new SeatModel.Change(change.showTimeMs(), change.seatId(), change.state()))
				.toList();
			this.cursor = showSeats.changes().cursor();
			List<SeatModel.Change> modelChanges = this.model.takeChanges();
			if (kind.equals("reconcile")) {
				// One reconciler run settles the payments it leased in the order its UPDATE ... RETURNING gives
				// them, which nothing fixes and nothing needs (M6's fourth review). Its sales are of different
				// seats for different buyers: a seat has one hold, a hold one live payment
				// (payments_one_live_per_hold) and a buyer one held seat (seats_one_hold_per_buyer), and a
				// sale needs the seat's current hold; so no sale of the run changes another's outcome, and
				// they share the step's show time. Only the order of their SOLD changes in the stream can
				// differ from the model's, and a reader of the stream ends with the same seats either way:
				// compared in seat order. (A stable sort: one seat's own changes would keep their order.)
				modelChanges = inSeatOrder(modelChanges);
				changes = inSeatOrder(changes);
			}
			check(step, "the new seat changes", modelChanges, changes);
			check(step, "triedTakenSeats", this.model.triedTakenSeats(), showSeats.triedTakenSeats());
			check(step, "races", 0L, showSeats.races());
			check(step, "secondTicketsRefused", 0L, showSeats.secondTicketsRefused());
			if (kind.equals("sale") || this.paymentModel != null) {
				checkTickets(step);
			}
			if (this.paymentModel != null) {
				check(step, "the payments", this.paymentModel.paymentRows(), paymentRows());
				check(step, "the bank's rows", this.paymentModel.bankRows(), bankRows());
				check(step, "the bank's events", this.paymentModel.eventRows(), eventRows());
			}
		}

		/** The seat-only run's steps, as before M4. */
		private String seatKind(int roll) {
			return (roll < 35) ? "hold" : (roll < 45) ? "extend" : (roll < 53) ? "release" : (roll < 68) ? "sale"
					: (roll < 83) ? "time" : (roll < 93) ? "sweep" : "best";
		}

		/** The paying run's steps: sales go through PaymentService, with retries, callbacks and the reconciler. */
		private String payingKind(int roll) {
			return (roll < 22) ? "hold" : (roll < 28) ? "extend" : (roll < 34) ? "release" : (roll < 46) ? "time"
					: (roll < 52) ? "sweep" : (roll < 54) ? "best" : (roll < 70) ? "pay" : (roll < 80) ? "retry"
							: (roll < 90) ? "callback" : "reconcile";
		}

		/**
		 * The fault for a pay step's first bank call: 6 in 10 none, 2 the answer lost, 2 the call
		 * dropped; for a retry, 7, 1.5 and 1.5.
		 */
		private PaymentModel.Fault fault(String kind) {
			int roll = this.random.nextInt(20);
			int none = kind.equals("pay") ? 12 : 14;
			return (roll < none) ? PaymentModel.Fault.NONE
					: (roll < none + (20 - none) / 2) ? PaymentModel.Fault.ANSWER_LOST : PaymentModel.Fault.DROPPED;
		}

		/** The sale, as a model ticket, {@link Sale.HoldGone} or the reason it was refused. */
		private Object sell(ShowSeats showSeats, GivenHold hold, UUID buyer, UUID payment) {
			try {
				Sale sale = this.service.sell(showSeats, hold.holdId(), hold.seatId(), buyer, payment);
				if (sale instanceof Sale.Sold sold) {
					Ticket ticket = sold.ticket();
					return new SeatModel.Ticket(ticket.seatId(), ticket.buyerId(), ticket.paymentId(), ticket.issuedAtMs());
				}
				return sale;
			}
			catch (TicketRefusedException ex) {
				return ex.reason();
			}
		}

		/** One copy of the event, delivered to the engine as Pretend Bank's sender would, and counted at the bank. */
		private String deliver(PaymentModel.Event event) {
			Map<String, Object> row = SeatModelTests.this.jdbc.sql("""
					SELECT o.event_id, o.charge_id, c.show_id, c.payer_ref, c.amount_coins, o.refund_id
					  FROM bank.outbox o JOIN bank.charges c ON c.id = o.charge_id
					 WHERE c.key = :key AND o.kind = :kind""")
				.param("key", event.key)
				.param("kind", event.kind)
				.query()
				.singleRow();
			UUID eventId = (UUID) Objects.requireNonNull(row.get("event_id"));
			CallbackResult result = SeatModelTests.this.payments.onBankEvent(new BankCallback(eventId, event.kind,
					(UUID) row.get("charge_id"), event.key, (UUID) row.get("show_id"), (String) row.get("payer_ref"),
					(Integer) row.get("amount_coins"), (UUID) row.get("refund_id")));
			SeatModelTests.this.jdbc.sql("UPDATE bank.outbox SET copies_sent = copies_sent + 1 WHERE event_id = :id")
				.param("id", eventId)
				.update();
			return "recorded " + result.recorded();
		}

		/** The engine's payments of the show that the model does not know yet. */
		private List<UUID> newPayments() {
			Map<UUID, Map<String, Object>> known = Objects.requireNonNull(this.paymentModel).paymentRows();
			return paymentIds().stream().filter((id) -> !known.containsKey(id)).toList();
		}

		private List<UUID> paymentIds() {
			return SeatModelTests.this.jdbc.sql("SELECT id FROM payments WHERE show_id = :showId")
				.param("showId", this.show.id())
				.query(UUID.class)
				.list();
		}

		private Map<UUID, Map<String, Object>> paymentRows() {
			Map<UUID, Map<String, Object>> rows = new TreeMap<>();
			SeatModelTests.this.jdbc.sql("""
					SELECT id, status, timed_out, settled_by, refund_reason, retry_found_charge, next_check_at,
					       settled_at_wall_ms
					  FROM payments WHERE show_id = :showId""")
				.param("showId", this.show.id())
				.query((rs, row) -> {
					Map<String, Object> payment = new TreeMap<>();
					String status = rs.getString("status");
					boolean open = status.equals("PENDING") || status.equals("UNKNOWN");
					payment.put("status", status);
					payment.put("timedOut", rs.getBoolean("timed_out"));
					payment.put("settledBy", Objects.requireNonNullElse(rs.getString("settled_by"), "-"));
					payment.put("refundReason", Objects.requireNonNullElse(rs.getString("refund_reason"), "-"));
					Boolean found = rs.getObject("retry_found_charge", Boolean.class);
					payment.put("retryFoundCharge", (found != null) ? found.toString() : "-");
					payment.put("nextCheckAt", open ? rs.getLong("next_check_at") : -1L);
					Long settledAt = rs.getObject("settled_at_wall_ms", Long.class);
					payment.put("settledAt", (settledAt != null) ? settledAt : -1L);
					return rows.put(rs.getObject("id", UUID.class), payment);
				})
				.list();
			return rows;
		}

		/** The bank's rows for the show's payments' keys (voids name no show, so by key). */
		private Map<UUID, String> bankRows() {
			Map<UUID, String> rows = new TreeMap<>();
			List<UUID> ids = paymentIds();
			if (ids.isEmpty()) {
				return rows;
			}
			SeatModelTests.this.jdbc.sql("SELECT key, status FROM bank.charges WHERE key = ANY (CAST(:keys AS uuid[]))")
				.param("keys", ids.stream().map(UUID::toString).toList().toString().replace('[', '{').replace(']', '}')
					.replace(" ", ""))
				.query((rs, row) -> rows.put(rs.getObject("key", UUID.class), rs.getString("status")))
				.list();
			return rows;
		}

		private List<String> eventRows() {
			return SeatModelTests.this.jdbc.sql("""
					SELECT c.key, o.kind, o.copies_sent FROM bank.outbox o JOIN bank.charges c ON c.id = o.charge_id
					 WHERE c.show_id = :showId""")
				.param("showId", this.show.id())
				.query((rs, row) -> rs.getObject("key", UUID.class) + " " + rs.getString("kind") + " "
						+ rs.getInt("copies_sent"))
				.list()
				.stream()
				.sorted()
				.toList();
		}

		/** A pay request's answer, as the model says them: the fields it checks, numbers as longs. */
		@SuppressWarnings("unchecked")
		private Map<String, Object> answer(PaymentAnswer answer) {
			Map<String, Object> body = SeatModelTests.this.json.readValue(answer.body(), Map.class);
			Map<String, Object> read = new TreeMap<>();
			read.put("status", answer.status());
			read.put("replayed", answer.replayed());
			read.put("paymentId", body.get("paymentId"));
			switch (answer.status()) {
				case 201 -> {
					Map<String, Object> ticket = (Map<String, Object>) Objects.requireNonNull(body.get("ticket"));
					read.put("chargeCount", body.get("chargeCount"));
					read.put("recoveredFromTimeout", body.get("recoveredFromTimeout"));
					read.put("settledBy", body.get("settledBy"));
					read.put("retryFoundCharge", body.get("retryFoundCharge"));
					read.put("seatId", ticket.get("seatId"));
					read.put("block", ticket.get("block"));
					read.put("boughtAtServerMs", ticket.get("boughtAtServerMs"));
				}
				case 202 -> {
					read.put("reason", body.get("reason"));
					read.put("staged", body.get("staged"));
					read.put("heldUntilMs", body.get("heldUntilMs"));
				}
				default -> {
					read.put("code", body.get("code"));
					Object refund = body.get("refund");
					read.put("refund", (refund instanceof Map<?, ?> map) ? map.get("status") : null);
				}
			}
			return longs(read);
		}

		/**
		 * Settles what the sequence left open, as the engine's jobs would, then checks the money and
		 * the seats: nothing charged twice, every charge with a ticket or a refund, every ticket with
		 * one charge, every captured payment with its ticket.
		 */
		private void settleAndCheck() {
			for (int round = 0; round < 10 && open() > 0; round++) {
				SeatModelTests.this.clock.advance(Duration.ofSeconds(31));
				SeatModelTests.this.outbox.deliverDue();
				while (!SeatModelTests.this.reconciler.reconcileOnce().isEmpty()) {
					SeatModelTests.this.outbox.deliverDue();
				}
			}
			this.steps.add("then the jobs settle what is left");
			check(STEPS + 1, "payments still open", 0L, open());
			MoneyCheckResult money = SeatModelTests.this.moneyCheck.check(this.show.id());
			check(STEPS + 1, "the money check", true, money.clean());
			SeatCheckResult seats = SeatModelTests.this.seatCheck.check(this.show.seats());
			check(STEPS + 1, "the seat check", true, seats.clean());
			long captured = Objects.requireNonNull(SeatModelTests.this.jdbc
				.sql("SELECT count(*) FROM payments WHERE show_id = :showId AND status = 'CAPTURED'")
				.param("showId", this.show.id())
				.query(Long.class)
				.single());
			check(STEPS + 1, "captured payments against tickets", seats.sold(), captured);
		}

		private long open() {
			return Objects.requireNonNull(SeatModelTests.this.jdbc.sql("""
					SELECT count(*) FROM payments WHERE show_id = :showId AND status IN ('PENDING', 'UNKNOWN', 'REFUND_DUE')""")
				.param("showId", this.show.id())
				.query(Long.class)
				.single());
		}

		private void checkTickets(int step) {
			List<SeatModel.Ticket> tickets = TestShows.tickets(SeatModelTests.this.jdbc, this.show.id())
				.stream()
				.map((row) -> new SeatModel.Ticket(row.seatId(), row.buyerId(), row.paymentId(), row.issuedAtMs()))
				.toList();
			check(step, "the tickets", this.model.tickets(), tickets);
		}

		/** Mostly the buyer's newest hold; sometimes an older one, another buyer's, or one that never existed. */
		private UUID anyHold(UUID buyer) {
			List<GivenHold> own = this.given.getOrDefault(buyer, List.of());
			int pick = this.random.nextInt(100);
			if (pick < 60 && !own.isEmpty()) {
				return own.getLast().holdId();
			}
			if (pick < 80 && !own.isEmpty()) {
				return own.get(this.random.nextInt(own.size())).holdId();
			}
			if (pick < 90) {
				List<GivenHold> others = this.given.entrySet()
					.stream()
					.filter((entry) -> !entry.getKey().equals(buyer))
					.map((entry) -> entry.getValue().getLast())
					.toList();
				if (!others.isEmpty()) {
					return others.get(this.random.nextInt(others.size())).holdId();
				}
			}
			return UUID.randomUUID();
		}

		/**
		 * Mostly the buyer's newest hold, sometimes an older one, or one that never existed. Never
		 * another buyer's: settle() always sells to the buyer whose hold it is.
		 */
		private GivenHold ownHold(UUID buyer) {
			List<GivenHold> own = this.given.getOrDefault(buyer, List.of());
			int pick = this.random.nextInt(100);
			if (pick < 75 && !own.isEmpty()) {
				return own.getLast();
			}
			if (pick < 95 && !own.isEmpty()) {
				return own.get(this.random.nextInt(own.size()));
			}
			return new GivenHold(UUID.randomUUID(), 1 + this.random.nextInt(HALL.seatCount()));
		}

		private String describe(UUID holdId) {
			for (Map.Entry<UUID, List<GivenHold>> entry : this.given.entrySet()) {
				int index = entry.getValue().stream().map(GivenHold::holdId).toList().indexOf(holdId);
				if (index >= 0) {
					return "hold " + (index + 1) + " of buyer " + this.show.buyers().indexOf(entry.getKey());
				}
			}
			return "an unknown hold";
		}

		private String describePayment(UUID paymentId) {
			PaymentModel.Payment payment = Objects.requireNonNull(this.paymentModel).payments().get(paymentId);
			return (payment != null) ? "the payment for " + describe(payment.holdId) : "payment " + paymentId;
		}

		private void check(int step, String what, @Nullable Object expected, @Nullable Object actual) {
			Object model = (expected instanceof Map<?, ?> map) ? longs(map) : expected;
			Object engine = (actual instanceof Map<?, ?> map) ? longs(map) : actual;
			if (!Objects.equals(model, engine)) {
				throw new SequenceFailure(this.seed, "step " + step + ": the engine and the model disagree on " + what
						+ ".\n  model:    " + model + "\n  engine:   " + engine, this.steps, null);
			}
		}

	}

	/** The map with every whole number as a long, so the model's ints meet the JSON reader's. */
	@SuppressWarnings("unchecked")
	private static <K> Map<K, Object> longs(Map<K, ?> map) {
		Map<K, Object> converted = new TreeMap<>();
		for (Map.Entry<K, ?> entry : map.entrySet()) {
			Object value = entry.getValue();
			if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
				value = ((Number) value).longValue();
			}
			else if (value instanceof Map<?, ?> nested) {
				value = longs((Map<Object, ?>) nested);
			}
			converted.put(entry.getKey(), value);
		}
		return converted;
	}

	/** The changes by seat, each seat's own in the order they came (the sort is stable). */
	private static List<SeatModel.Change> inSeatOrder(List<SeatModel.Change> changes) {
		return changes.stream().sorted(Comparator.comparingInt(SeatModel.Change::seatId)).toList();
	}

}
