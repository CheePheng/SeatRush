package dev.seatrush.engine.seats;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.LongStream;

import dev.seatrush.engine.bank.PretendBankOutbox;
import dev.seatrush.engine.payments.FaultyBank;
import dev.seatrush.engine.payments.MoneyCheck;
import dev.seatrush.engine.payments.MoneyCheckResult;
import dev.seatrush.engine.payments.MutableClock;
import dev.seatrush.engine.payments.PaymentReconciler;
import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.payments.PaymentTest;
import dev.seatrush.engine.seats.TestShows.SeatRow;
import dev.seatrush.engine.seats.TestShows.TestShow;
import dev.seatrush.engine.seats.TestShows.TicketRow;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import dev.seatrush.engine.show.WallClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * No seat sold twice, and every buyer charged once, under load (ARCHITECTURE.md 6.5, Section 12):
 * 5,000 buyers, each on its own virtual thread, race for 100 seats with random holds, fallbacks,
 * extensions, releases and expiries while the show's sweeper runs ({@link Crowd}), and pay through
 * {@code PaymentService} (since M4, from M3's review): some payments staged to time out, some with
 * their answer lost or their call dropped, retried with the same key or left for the reconciler.
 * Holds last 200 ms of show time at normal speed, so many run out while their buyer thinks, or while
 * a staged payment waits 4 s: they are swept, taken by buyers trying again, or still sold, and late
 * charges are refunded. Once the crowd is done, the callbacks and the reconciler settle what is left.
 *
 * <p>Each seed prints its line: the seat counts, captured payments and tickets (equal), and the
 * money counts. {@code -Dseatrush.seed=N} runs seed N only.
 */
@PaymentTest
class SeatConcurrencyTests {

	static final Hall HALL = new Hall(10, 10);

	static final int BUYERS = 5_000;

	/** Holds of 200 ms, the sweeper every 50 ms: show time at normal speed, so real milliseconds. */
	static final SeatSettings SETTINGS = new SeatSettings(200, 10, 50);

	static final int PRICE = 48;

	@Autowired
	private ShowStore shows;

	@Autowired
	private SeatService seats;

	@Autowired
	private SeatCheck check;

	@Autowired
	private JdbcClient jdbc;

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

	static LongStream seeds() {
		Long only = Long.getLong("seatrush.seed");
		return (only != null) ? LongStream.of(only) : LongStream.rangeClosed(1, 5);
	}

	@AfterEach
	void switchFaultsOff() {
		this.bank.reset();
	}

	@ParameterizedTest(name = "seed {0}")
	@MethodSource("seeds")
	void fiveThousandBuyersRaceForAHundredSeatsAndPayOnce(long seed) throws Exception {
		TestShow show = TestShows.create(this.shows, this.seats, HALL, new ShowClock(WallClock.system()), SETTINGS,
				BUYERS);
		LongAdder sweptSeats = new LongAdder();
		long started = System.nanoTime();
		Crowd.Tally tally;
		long sweeps;
		try (SeatSweeper sweeper = SeatSweeper.start(show.seats(), (s) -> {
			List<Integer> freed = this.seats.sweep(s);
			sweptSeats.add(freed.size());
			return freed;
		})) {
			tally = Crowd.run(show.seats(), show.buyers(), Crowd.paying(this.seats, this.payments, this.bank, PRICE),
					seed);
			sweeps = sweeper.sweeps();
			assertThat(sweeper.failures()).isZero();
		}
		long crowdMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
		this.bank.reset();
		int drainRounds = settle(show);
		long wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

		SeatCheckResult result = this.check.check(show.seats());
		MoneyCheckResult money = this.moneyCheck.check(show.id());
		Map<String, Long> byStatus = countBy("status", show);
		Map<String, Long> bySettledBy = countBy("settled_by", show);
		long captured = byStatus.getOrDefault("CAPTURED", 0L);
		ShowSeats seats = show.seats();
		System.out.printf("concurrency seed=%d buyers=%d seats=%d races=%d triedTakenSeats=%d "
				+ "secondTicketsRefused=%d seatLedgerMismatches=%d seatsWithTwoTickets=%d sold=%d capturedPayments=%d "
				+ "tickets=%d chargedTwice=%d chargesWithoutTicketOrRefund=%d ticketsWithoutOneCharge=%d | %s | "
				+ "payments %s, settled by %s, paymentsRetried=%d, drain rounds %d | %s sweeps=%d sweptSeats=%d "
				+ "crowdMs=%d wallMs=%d%n", seed, BUYERS, HALL.seatCount(), seats.races(), seats.triedTakenSeats(),
				result.secondTicketsRefused(), result.seatLedgerMismatches(), result.seatsWithTwoTickets(), result.sold(),
				captured, money.tickets(), money.chargedTwice(), money.chargesWithoutTicketOrRefund(),
				money.ticketsWithoutOneCharge(), money, byStatus, bySettledBy, seats.paymentsRetried(), drainRounds, tally,
				sweeps, sweptSeats.sum(), crowdMs, wallMs);

		assertThat(result.secondTicketsRefused()).isZero();
		assertThat(result.seatLedgerMismatches()).isZero();
		assertThat(result.seatsWithTwoTickets()).isZero();
		assertThat(result.sold()).isLessThanOrEqualTo(HALL.seatCount());

		// Charged once: captured payments equal tickets, and the bank's ledger agrees with the tickets.
		assertThat(captured).isEqualTo(result.sold());
		assertThat(money.tickets()).isEqualTo(result.sold());
		assertThat(money.chargedTwice()).isZero();
		assertThat(money.chargesWithoutTicketOrRefund()).isZero();
		assertThat(money.ticketsWithoutOneCharge()).isZero();
		assertThat(byStatus.keySet()).as("every payment settled").doesNotContain("PENDING", "UNKNOWN", "REFUND_DUE");
		assertThat(tally.paid.sum()).isPositive();
		assertThat(tally.timedOut.sum()).isPositive();
		assertThat(tally.retried.sum()).isPositive();

		// Every ticket a 201 named is in the database, and no buyer has two.
		List<TicketRow> tickets = TestShows.tickets(this.jdbc, show.id());
		assertThat(tickets).extracting(TicketRow::id).containsAll(tally.ticketsAnswered);
		assertThat(tally.ticketsAnswered).hasSize((int) tally.sold.sum());
		assertThat(tickets).extracting(TicketRow::buyerId).doesNotHaveDuplicates();
		assertThat(tally.refused.sum()).isZero();
		assertThat(tally.alreadyHolding.sum()).isZero();

		// Every failed attempt at a seat was classified, as a race or a try at a taken seat.
		assertThat(seats.races() + seats.triedTakenSeats())
			.isGreaterThanOrEqualTo(tally.seatTaken.sum() + tally.soldOut.sum() + tally.fellBack.sum());

		// Replaying the show's stream gives each seat's final state: for each seat, the stream's
		// order is the order of the commits.
		Map<Integer, SeatState> replayed = new HashMap<>();
		seats.changes().since(0).forEach((change) -> replayed.put(change.seatId(), change.state()));
		for (SeatRow row : TestShows.seats(this.jdbc, show.id())) {
			assertThat(replayed.getOrDefault(row.seatId(), SeatState.FREE)).as("seat %d", row.seatId())
				.isEqualTo(row.status());
		}
	}

	/**
	 * Settles what the crowd left open, as the engine's jobs would: moves the wall clock on 31 s a
	 * round, sends the callbacks that are due and runs the reconciler until it has nothing to do.
	 * @return the rounds it took
	 */
	private int settle(TestShow show) {
		for (int round = 1; round <= 20; round++) {
			if (open(show) == 0) {
				return round - 1;
			}
			this.clock.advance(Duration.ofSeconds(31));
			this.outbox.deliverDue();
			while (!this.reconciler.reconcileOnce().isEmpty()) {
				this.outbox.deliverDue();
			}
		}
		throw new AssertionError(open(show) + " payments still open after 20 rounds");
	}

	private long open(TestShow show) {
		return Objects.requireNonNull(this.jdbc.sql("""
				SELECT count(*) FROM payments WHERE show_id = :showId AND status IN ('PENDING', 'UNKNOWN', 'REFUND_DUE')""")
			.param("showId", show.id())
			.query(Long.class)
			.single());
	}

	private Map<String, Long> countBy(String column, TestShow show) {
		Map<String, Long> counts = new TreeMap<>();
		this.jdbc.sql("SELECT coalesce(" + column + ", '-') AS v, count(*) AS n FROM payments WHERE show_id = :showId GROUP BY 1")
			.param("showId", show.id())
			.query((rs, row) -> counts.put(rs.getString("v"), rs.getLong("n")))
			.list();
		return counts;
	}

}
