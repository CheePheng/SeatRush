package dev.seatrush.engine.payments;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import dev.seatrush.engine.bank.PretendBankOutbox;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.SeatCheckResult;
import dev.seatrush.engine.seats.TestShows;
import dev.seatrush.engine.seats.TestShows.TicketRow;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The seeded fault-injection run (ARCHITECTURE.md Section 12; TASKS.md M3, Done when): 1,000
 * payments, each for a hold in a show of its own, 100 at a time, with the shipped timings. Faults:
 * 10% of first bank calls answer late (staged, so the engine's 4 s read times out); 3% never reach
 * the bank (the connection dropped); every callback comes twice, refunds' sometimes before their
 * charges'; for 25% of payments the bank's sender is 2 minutes behind with the callbacks (written
 * into its outbox), so the reconciler has work; 5% get a stray extra copy of their charge's callback
 * at once; the reconciler is stopped mid-step (an Error, as a crash) at one bank call in ten, and
 * rerun (after its lease runs out), until the last stretch. Right after a payment's first answer, if it was a {@code 202}, its plan picks what happens
 * next: a retry at once, a retry 50 to 450 ms later, a retry once another path has settled it, a
 * second key for the same hold, no retry at all, or the hold lost first (run out, then swept or
 * taken by another buyer), then maybe a retry. Meanwhile the wall clock runs at three times real
 * time, and the callbacks and the reconciler run, until a last stretch settles whatever is left.
 *
 * <p>At the end every payment is settled ({@code CAPTURED}, {@code REFUNDED} or {@code CANCELLED}),
 * and the money check, comparing the bank's ledger with the tickets, prints {@code chargedTwice=0},
 * {@code chargesWithoutTicketOrRefund=0} and {@code ticketsWithoutOneCharge=0}. The master seed is
 * printed; {@code -Dseatrush.seed=N} reruns a plan. The seed fixes each payment's plan, not which
 * thread wins a race, so a rerun does not repeat a run exactly.
 */
class PaymentFaultInjectionTests extends PaymentTestSupport {

	static final int PAYMENTS = 1_000;

	static final int AT_ONCE = 100;

	/** How much faster than real time the wall clock runs while the payments are made. */
	static final int CLOCK_SPEED = 3;

	/** What happens after a payment's first answer, if it was a 202. */
	enum Then {

		/** The same key again at once. */
		RETRY_AT_ONCE,

		/** The same key again 50 to 450 ms later. */
		RETRY_LATER,

		/** The same key again once a callback or the reconciler has settled the payment. */
		RETRY_AFTER_SETTLED,

		/** A second key for the same hold. */
		SECOND_KEY,

		/** No retry: a callback or the reconciler settles it. */
		NEVER_RETRY,

		/** The hold runs out and is swept, then maybe a retry. */
		HOLD_LOST_SWEPT,

		/** The hold runs out and another buyer takes the seat, then maybe a retry. */
		HOLD_LOST_TAKEN

	}

	/**
	 * A payment's plan.
	 * @param late whether its first bank call is staged to answer late
	 * @param dropped whether its first bank call never reaches the bank
	 * @param callbacksBehind whether the bank's sender is 2 minutes behind with this charge's
	 * callbacks, so the reconciler, or a retry, gets there first
	 * @param extraCopy whether a stray extra copy of its charge's callback comes at once
	 */
	record Plan(int index, boolean late, boolean dropped, Then then, boolean callbacksBehind, boolean extraCopy,
			boolean retryAfterHoldLost) {

		static Plan of(int index, SplittableRandom random) {
			boolean late = random.nextInt(100) < 10;
			boolean dropped = !late && random.nextInt(100) < 3;
			int pick = random.nextInt(100);
			Then then = (pick < 25) ? Then.RETRY_AT_ONCE : (pick < 40) ? Then.RETRY_LATER
					: (pick < 50) ? Then.RETRY_AFTER_SETTLED : (pick < 60) ? Then.SECOND_KEY
							: (pick < 75) ? Then.NEVER_RETRY : (pick < 88) ? Then.HOLD_LOST_SWEPT : Then.HOLD_LOST_TAKEN;
			boolean callbacksBehind = random.nextInt(100) < 25;
			boolean extraCopy = random.nextInt(100) < 5;
			boolean retryAfterHoldLost = random.nextBoolean();
			return new Plan(index, late, dropped, then, callbacksBehind, extraCopy, retryAfterHoldLost);
		}

	}

	/** One payment's run. */
	static final class Run {

		final Plan plan;

		final Scene scene;

		final HoldOutcome.Held held;

		final String key = UUID.randomUUID().toString();

		final List<PaymentAnswer> answers = new ArrayList<>();

		Run(Plan plan, Scene scene, HoldOutcome.Held held) {
			this.plan = plan;
			this.scene = scene;
			this.held = held;
		}

	}

	/** A copy of a callback the engine took, in the order the engine got them. */
	record Delivered(long order, UUID chargeKey, String kind, String answer) {
	}

	private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

	private final AtomicLong deliveryOrder = new AtomicLong();

	private final ConcurrentLinkedQueue<Delivered> delivered = new ConcurrentLinkedQueue<>();

	private final AtomicLong reconcilerStops = new AtomicLong();

	private final AtomicLong reconcilerRuns = new AtomicLong();

	@Test
	void aThousandPaymentsWithFaultsAreEachChargedOnce() throws Exception {
		Long only = Long.getLong("seatrush.seed");
		long master = (only != null) ? only : new SplittableRandom().nextLong();
		System.out.println("fault injection: master seed " + master + " (rerun it with -Dseatrush.seed=" + master + "), "
				+ PAYMENTS + " payments, " + AT_ONCE + " at a time");
		SplittableRandom seeds = new SplittableRandom(master);
		List<Plan> plans = new ArrayList<>(PAYMENTS);
		for (int i = 0; i < PAYMENTS; i++) {
			plans.add(Plan.of(i, seeds.split()));
		}
		SplittableRandom chaosRandom = seeds.split();
		long started = System.nanoTime();

		// Each payment's own show (2 seats, the payer and a rival) and hold.
		List<Run> runs = new ArrayList<>(PAYMENTS);
		for (Plan plan : plans) {
			Scene scene = scene(new Hall(1, 2), 2);
			runs.add(new Run(plan, scene, hold(scene, 0, 1)));
		}
		long setUpMs = millisSince(started);

		ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
		AtomicBoolean chaosOn = new AtomicBoolean(true);
		this.bank.stopReconcilerAt((point) -> {
			synchronized (chaosRandom) {
				return chaosRandom.nextInt(10) == 0;
			}
		});
		Future<?> chaos = executor.submit(() -> {
			long last = System.nanoTime();
			while (chaosOn.get()) {
				// The wall clock runs at three times real time, whatever the machine's load: a late
				// answer's 4 s wait is 12 s of it, before its callback (16 s) or the reconciler's look
				// (20 s) falls due.
				long now = System.nanoTime();
				this.clock.advance(Duration.ofNanos(CLOCK_SPEED * (now - last)));
				last = now;
				deliver();
				reconcile();
				sleep(25);
			}
			return null;
		});

		// Each payment: its first attempt, then at once what its plan says.
		inParallel(executor, runs, (run) -> {
			if (run.plan.dropped()) {
				this.bank.dropNextChargeOf(run.scene.buyer(0));
			}
			run.answers.add(pay(run.scene, 0, run.key, run.held, run.plan.late()));
			if (run.plan.callbacksBehind()) {
				callbacksBehind(run);
			}
			then(run, chaosRandom);
		});
		long paidMs = millisSince(started);

		chaosOn.set(false);
		chaos.get(60, TimeUnit.SECONDS);

		// Drain: the clock moves on 5 s a round until every payment is settled and every copy sent.
		// The reconciler is still stopped at random for the first 20 rounds; then it runs freely.
		int rounds = 0;
		while (rounds < 200 && (open(runs) > 0 || unsentCopies(runs) > 0)) {
			rounds++;
			if (rounds == 21) {
				this.bank.stopReconcilerAt(null);
			}
			this.clock.advance(Duration.ofSeconds(5));
			deliver();
			reconcile();
		}
		this.bank.stopReconcilerAt(null);
		long allMs = millisSince(started);
		executor.shutdown();

		Report report = report(runs);
		System.out.println("fault injection: " + report.line() + "; set-up " + setUpMs + " ms, every request answered at "
				+ paidMs + " ms, all settled after " + rounds + " drain rounds at " + allMs + " ms");
		System.out.println("fault injection: " + report.money() + " | secondTicketsRefused=" + report.seats().secondTicketsRefused()
				+ " seatLedgerMismatches=" + report.seats().seatLedgerMismatches());

		assertThat(open(runs)).as("payments still open").isZero();
		assertThat(unsentCopies(runs)).as("callback copies not sent").isZero();
		assertThat(report.money().chargedTwice()).isZero();
		assertThat(report.money().chargesWithoutTicketOrRefund()).isZero();
		assertThat(report.money().ticketsWithoutOneCharge()).isZero();
		assertThat(report.seats().secondTicketsRefused()).isZero();
		assertThat(report.seats().seatLedgerMismatches()).isZero();
		checkEachRun(runs);
	}

	/** One payment's follow-up, from its plan. */
	private void then(Run run, SplittableRandom chaosRandom) {
		PaymentAnswer first = run.answers.getFirst();
		if (run.plan.extraCopy()) {
			extraCopyOfTheChargeEvent(run);
		}
		if (first.status() != 202) {
			// Settled already: a replay must give the same answer.
			PaymentAnswer replay = pay(run.scene, 0, run.key, run.held, false);
			assertThat(replay.body()).isEqualTo(first.body());
			return;
		}
		switch (run.plan.then()) {
			case RETRY_AT_ONCE -> run.answers.add(pay(run.scene, 0, run.key, run.held, false));
			case RETRY_LATER -> {
				long wait;
				synchronized (chaosRandom) {
					wait = 50 + chaosRandom.nextInt(400);
				}
				sleep(wait);
				run.answers.add(pay(run.scene, 0, run.key, run.held, false));
			}
			case RETRY_AFTER_SETTLED -> {
				UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
				while (payment(paymentId).status().open() && System.nanoTime() < deadline) {
					sleep(20);
				}
				run.answers.add(pay(run.scene, 0, run.key, run.held, false));
			}
			case SECOND_KEY -> run.answers.add(pay(run.scene, 0, UUID.randomUUID().toString(), run.held, false));
			case NEVER_RETRY -> {
				// The callbacks and the reconciler settle it.
			}
			case HOLD_LOST_SWEPT, HOLD_LOST_TAKEN -> {
				run.scene.wall().advanceMs(run.held.heldUntilMs());
				if (run.plan.then() == Then.HOLD_LOST_SWEPT) {
					this.seats.sweep(run.scene.seats());
				}
				else {
					// Taken by the rival, if it was not sold meanwhile.
					this.seats.hold(run.scene.seats(), run.scene.buyer(1), 1, false);
				}
				if (run.plan.retryAfterHoldLost()) {
					run.answers.add(pay(run.scene, 0, run.key, run.held, false));
				}
			}
		}
	}

	/**
	 * The bank's sender falls 2 minutes behind with this charge's callbacks (a fault the test writes
	 * into the bank's outbox): copies not yet sent are due 2 minutes later.
	 */
	private void callbacksBehind(Run run) {
		this.jdbc.sql("""
				UPDATE bank.outbox o SET due_at = o.due_at + 120000
				  FROM bank.charges c
				 WHERE c.id = o.charge_id AND c.show_id = :showId AND o.copies_sent = 0""")
			.param("showId", run.scene.id())
			.update();
	}

	/** A stray copy of the payment's charge callback, posted now, out of the bank's order. */
	private void extraCopyOfTheChargeEvent(Run run) {
		List<PretendBankOutbox.Event> events = this.jdbc.sql("""
				SELECT o.event_id, o.kind, o.charge_id, c.key, c.show_id, c.payer_ref, c.amount_coins, o.refund_id
				  FROM bank.outbox o JOIN bank.charges c ON c.id = o.charge_id
				 WHERE c.show_id = :showId AND o.kind = 'charge.succeeded'""")
			.param("showId", run.scene.id())
			.query((rs, row) -> new PretendBankOutbox.Event(Objects.requireNonNull(rs.getObject("event_id", UUID.class)),
					rs.getString("kind"), Objects.requireNonNull(rs.getObject("charge_id", UUID.class)),
					Objects.requireNonNull(rs.getObject("key", UUID.class)), rs.getObject("show_id", UUID.class),
					rs.getString("payer_ref"), rs.getObject("amount_coins", Integer.class),
					rs.getObject("refund_id", UUID.class)))
			.list();
		for (PretendBankOutbox.Event event : events) {
			try {
				HttpRequest request = HttpRequest
					.newBuilder(URI.create("http://127.0.0.1:" + this.bankConnector.localPort() + PretendBankOutbox.CALLBACK_PATH))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(this.json.writeValueAsString(event)))
					.build();
				HttpResponse<String> response = this.http.send(request, HttpResponse.BodyHandlers.ofString());
				this.delivered.add(new Delivered(this.deliveryOrder.incrementAndGet(), event.chargeKey(), event.kind(),
						response.body()));
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		}
	}

	private void deliver() {
		List<PretendBankOutbox.Delivery> sent;
		do {
			sent = this.outbox.deliverDue();
			for (PretendBankOutbox.Delivery delivery : sent) {
				if (delivery.taken()) {
					this.delivered.add(new Delivered(this.deliveryOrder.incrementAndGet(), delivery.event().chargeKey(),
							delivery.event().kind(), delivery.answer()));
				}
			}
		}
		while (sent.size() >= 50);
	}

	private void reconcile() {
		while (true) {
			this.reconcilerRuns.incrementAndGet();
			List<PaymentReconciler.Reconciled> run;
			try {
				run = FaultyBank.asReconciler(() -> this.reconciler.reconcileOnce());
			}
			catch (FaultyBank.ReconcilerStopped stopped) {
				this.reconcilerStops.incrementAndGet();
				return;
			}
			if (run.size() < 20) {
				return;
			}
		}
	}

	private long open(List<Run> runs) {
		return count("""
				SELECT count(*) FROM payments
				 WHERE show_id = ANY (CAST(:shows AS uuid[])) AND status IN ('PENDING', 'UNKNOWN', 'REFUND_DUE')""",
				Map.of("shows", showArray(runs)));
	}

	private long unsentCopies(List<Run> runs) {
		return count("""
				SELECT count(*) FROM bank.outbox o JOIN bank.charges c ON c.id = o.charge_id
				 WHERE c.show_id = ANY (CAST(:shows AS uuid[])) AND o.copies_sent < 2""", Map.of("shows", showArray(runs)));
	}

	private static String showArray(List<Run> runs) {
		StringBuilder array = new StringBuilder("{");
		for (Run run : runs) {
			if (array.length() > 1) {
				array.append(',');
			}
			array.append(run.scene.id());
		}
		return array.append('}').toString();
	}

	record Report(String line, MoneyCheckResult money, SeatCheckResult seats) {
	}

	private Report report(List<Run> runs) {
		MoneyCheckResult money = new MoneyCheckResult(0, 0, 0, 0, 0, 0);
		long secondTickets = 0;
		long ledger = 0;
		for (Run run : runs) {
			money = money.plus(this.moneyCheck.check(run.scene.id()));
			SeatCheckResult seats = this.seatCheck.check(run.scene.seats());
			secondTickets += seats.secondTicketsRefused();
			ledger += seats.seatLedgerMismatches();
		}
		String shows = showArray(runs);
		Map<String, Long> statuses = grouped("""
				SELECT status AS k, count(*) AS n FROM payments WHERE show_id = ANY (CAST(:shows AS uuid[])) GROUP BY status""",
				shows);
		Map<String, Long> settledBy = grouped("""
				SELECT coalesce(settled_by, '-') AS k, count(*) AS n FROM payments
				 WHERE show_id = ANY (CAST(:shows AS uuid[])) AND status <> 'CANCELLED' GROUP BY settled_by""", shows);
		long voids = count("SELECT count(*) FROM bank.charges c JOIN payments p ON p.id = c.key "
				+ "WHERE p.show_id = ANY (CAST(:shows AS uuid[])) AND c.status = 'VOIDED'", Map.of("shows", shows));
		long timedOut = count("SELECT count(*) FROM payments WHERE show_id = ANY (CAST(:shows AS uuid[])) AND timed_out",
				Map.of("shows", shows));
		Map<String, Long> firstAnswers = new TreeMap<>();
		Map<String, Long> unknownReasons = new TreeMap<>();
		long late = 0;
		long dropped = 0;
		long behind = 0;
		for (Run run : runs) {
			late += run.plan.late() ? 1 : 0;
			dropped += run.plan.dropped() ? 1 : 0;
			behind += run.plan.callbacksBehind() ? 1 : 0;
			PaymentAnswer first = run.answers.getFirst();
			firstAnswers.merge(String.valueOf(first.status()), 1L, Long::sum);
			if (first.status() == 202) {
				Map<String, Object> body = body(first);
				unknownReasons.merge(body.get("reason") + (Boolean.TRUE.equals(body.get("staged")) ? " (staged)" : " (not staged)"),
						1L, Long::sum);
			}
		}
		Map<UUID, Boolean> ours = new HashMap<>();
		this.jdbc.sql("SELECT id FROM payments WHERE show_id = ANY (CAST(:shows AS uuid[]))")
			.param("shows", shows)
			.query(UUID.class)
			.list()
			.forEach((id) -> ours.put(id, true));
		long copies = 0;
		long duplicates = 0;
		Map<UUID, long[]> firstOfKind = new ConcurrentHashMap<>();
		for (Delivered copy : this.delivered) {
			if (!ours.containsKey(copy.chargeKey())) {
				continue;
			}
			copies++;
			if (copy.answer().contains("\"recorded\":false")) {
				duplicates++;
			}
			long[] first = firstOfKind.computeIfAbsent(copy.chargeKey(), (key) -> new long[] { Long.MAX_VALUE, Long.MAX_VALUE });
			int slot = "charge.refunded".equals(copy.kind()) ? 1 : 0;
			first[slot] = Math.min(first[slot], copy.order());
		}
		long refundFirst = firstOfKind.values().stream().filter((first) -> first[1] < first[0]).count();
		String line = "payments asked for " + PAYMENTS + " holds (" + late + " first calls answered late, " + dropped
				+ " dropped before the bank, " + behind + " with the bank's callbacks 2 minutes behind); payment rows " + statuses.values().stream().mapToLong(Long::longValue).sum()
				+ " " + statuses + "; first answers " + firstAnswers + ", 202 reasons " + unknownReasons
				+ "; settledBy " + settledBy + "; timed out " + timedOut + "; voids " + voids + "; callbacks taken " + copies
				+ " (duplicates dropped " + duplicates + ", refund events before their charge's " + refundFirst
				+ "); reconciler runs " + this.reconcilerRuns.get() + ", stopped mid-step " + this.reconcilerStops.get()
				+ " times and rerun";
		return new Report(line, money, new SeatCheckResult(0, secondTickets, ledger, 0, 0));
	}

	/** Every payment's end state matches what its requests were told. */
	private void checkEachRun(List<Run> runs) {
		for (Run run : runs) {
			List<Payment> payments = paymentsOf(run.held.holdId());
			List<TicketRow> tickets = TestShows.tickets(this.jdbc, run.scene.id());
			List<Payment> captured = payments.stream().filter((payment) -> payment.status() == PaymentStatus.CAPTURED).toList();
			assertThat(captured).as("payment %d: captured payments", run.plan.index()).hasSizeLessThanOrEqualTo(1);
			assertThat(tickets).as("payment %d: tickets", run.plan.index()).hasSize(captured.size());
			assertThat(payments).as("payment %d: open payments", run.plan.index())
				.allSatisfy((payment) -> assertThat(payment.status()).isIn(PaymentStatus.CAPTURED, PaymentStatus.REFUNDED,
						PaymentStatus.CANCELLED));
			for (Payment payment : payments) {
				long refunds = count("SELECT count(*) FROM refunds WHERE payment_id = :id", Map.of("id", payment.id()));
				assertThat(refunds).as("payment %d: refunds", run.plan.index())
					.isEqualTo(payment.status() == PaymentStatus.REFUNDED ? 1 : 0);
			}
			for (PaymentAnswer answer : run.answers) {
				if (answer.status() == 201) {
					assertThat(tickets).as("payment %d: a 201 with no ticket", run.plan.index()).hasSize(1);
					assertThat(ticketId(body(answer))).isEqualTo(tickets.getFirst().id());
				}
				else {
					assertThat(answer.status()).as("payment %d: %s", run.plan.index(), answer.body()).isIn(202, 409);
				}
			}
		}
	}

	private Map<String, Long> grouped(String sql, String shows) {
		Map<String, Long> groups = new TreeMap<>();
		this.jdbc.sql(sql).param("shows", shows).query((rs, row) -> groups.put(rs.getString("k"), rs.getLong("n"))).list();
		return groups;
	}

	private static void inParallel(ExecutorService executor, List<Run> runs, java.util.function.Consumer<Run> work)
			throws Exception {
		Semaphore slots = new Semaphore(AT_ONCE);
		List<Future<?>> futures = new ArrayList<>(runs.size());
		for (Run run : runs) {
			futures.add(executor.submit(() -> {
				slots.acquire();
				try {
					work.accept(run);
				}
				finally {
					slots.release();
				}
				return null;
			}));
		}
		for (Future<?> future : futures) {
			future.get(5, TimeUnit.MINUTES);
		}
	}

	private static long millisSince(long startNanos) {
		return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
	}

	private static void sleep(long ms) {
		try {
			Thread.sleep(ms);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
