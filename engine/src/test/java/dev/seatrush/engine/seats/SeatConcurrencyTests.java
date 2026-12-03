package dev.seatrush.engine.seats;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.LongStream;

import dev.seatrush.engine.seats.TestShows.SeatRow;
import dev.seatrush.engine.seats.TestShows.TestShow;
import dev.seatrush.engine.seats.TestShows.TicketRow;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import dev.seatrush.engine.show.WallClock;
import dev.seatrush.engine.testdb.WithTestDatabase;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * No seat sold twice under load (ARCHITECTURE.md 6.5, Section 12): 5,000 buyers, each on its own
 * virtual thread, race for 100 seats with random holds, fallbacks, extensions, releases, expiries
 * and sales, while the show's sweeper runs ({@link Crowd}). Holds last 200 ms of show time at
 * normal speed, so many run out while their buyer thinks: they are swept, taken by buyers trying
 * again, or still sold. Each seed prints its line. {@code -Dseatrush.seed=N} runs seed N only.
 */
@WithTestDatabase
@SpringBootTest
class SeatConcurrencyTests {

	static final Hall HALL = new Hall(10, 10);

	static final int BUYERS = 5_000;

	/** Holds of 200 ms, the sweeper every 50 ms: show time at normal speed, so real milliseconds. */
	static final SeatSettings SETTINGS = new SeatSettings(200, 10, 50);

	@Autowired
	private ShowStore shows;

	@Autowired
	private SeatService seats;

	@Autowired
	private SeatCheck check;

	@Autowired
	private JdbcClient jdbc;

	static LongStream seeds() {
		Long only = Long.getLong("seatrush.seed");
		return (only != null) ? LongStream.of(only) : LongStream.rangeClosed(1, 5);
	}

	@ParameterizedTest(name = "seed {0}")
	@MethodSource("seeds")
	void fiveThousandBuyersRaceForAHundredSeats(long seed) throws Exception {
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
			tally = Crowd.run(show.seats(), show.buyers(), Crowd.engine(this.seats, this.jdbc), seed);
			sweeps = sweeper.sweeps();
			assertThat(sweeper.failures()).isZero();
		}
		long wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
		SeatCheckResult result = this.check.check(show.seats());
		ShowSeats seats = show.seats();
		System.out.printf("concurrency seed=%d buyers=%d seats=%d races=%d triedTakenSeats=%d "
				+ "secondTicketsRefused=%d seatLedgerMismatches=%d seatsWithTwoTickets=%d sold=%d | %s sweeps=%d "
				+ "sweptSeats=%d wallMs=%d%n", seed, BUYERS, HALL.seatCount(), seats.races(), seats.triedTakenSeats(),
				result.secondTicketsRefused(), result.seatLedgerMismatches(), result.seatsWithTwoTickets(),
				result.sold(), tally, sweeps, sweptSeats.sum(), wallMs);

		assertThat(result.secondTicketsRefused()).isZero();
		assertThat(result.seatLedgerMismatches()).isZero();
		assertThat(result.seatsWithTwoTickets()).isZero();
		assertThat(result.sold()).isLessThanOrEqualTo(HALL.seatCount());

		// Every sale the engine reported is a ticket in the database, and nothing else is.
		List<TicketRow> tickets = TestShows.tickets(this.jdbc, show.id());
		assertThat(tickets).hasSize((int) tally.sold.sum());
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

}
