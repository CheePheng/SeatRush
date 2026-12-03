package dev.seatrush.engine.seats;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.seatrush.engine.seats.TestShows.TestShow;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import dev.seatrush.engine.testdb.WithTestDatabase;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The seeded randomized model test (ARCHITECTURE.md D29, Section 12): random sequences of holds
 * (some with the fallback), extensions, releases, the passing of show time, sweeps, sales and
 * suggested-seat reads, run on PostgreSQL and on a small model ({@link SeatModel}). After every
 * step, the answer, every seat row, the tickets, the show's new seat changes and the counters must
 * match the model.
 *
 * <p>Each sequence has its own show (one row of 5 seats, 3 buyers, a clock moved by hand), so the
 * sequences run 8 at a time. A run prints its master seed; a failure names the sequence's seed and
 * its steps. {@code -Dseatrush.seed=N} runs sequence N alone and prints its steps.
 */
@WithTestDatabase
@SpringBootTest
class SeatModelTests {

	static final int SEQUENCES = 1_000;

	static final int STEPS = 30;

	static final Hall HALL = new Hall(1, 5);

	static final int BUYERS = 3;

	/** The show's hold length, with 2 extensions instead of 10, so that sequences reach the limit. */
	static final SeatSettings SETTINGS = new SeatSettings(120_000, 2, 1_000);

	@Autowired
	private ShowStore shows;

	@Autowired
	private SeatService seats;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void randomSequencesOfSeatStepsMatchTheModel() throws Exception {
		Long only = Long.getLong("seatrush.seed");
		if (only != null) {
			List<String> steps = new Sequence(only).run();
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
				runs.add(pool.submit(() -> new Sequence(seed).run()));
			}
			for (Future<List<String>> run : runs) {
				try {
					steps += run.get().size();
				}
				catch (ExecutionException ex) {
					if (first == null) {
						first = (ex.getCause() instanceof AssertionError failed) ? failed
								: new AssertionError("A sequence failed", ex.getCause());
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

	/** A hold a buyer was given: its id and seat. */
	private record GivenHold(UUID holdId, int seatId) {
	}

	/** One sequence: its own show, model and seeded steps. */
	private final class Sequence {

		private final long seed;

		private final SplittableRandom random;

		private final ManualWallClock wall = new ManualWallClock();

		private final TestShow show;

		private final SeatModel model = new SeatModel(HALL, SETTINGS);

		private final Map<UUID, List<GivenHold>> given = new HashMap<>();

		private final List<UUID> payments = new ArrayList<>();

		private final List<String> steps = new ArrayList<>();

		private long cursor;

		Sequence(long seed) {
			this.seed = seed;
			this.random = new SplittableRandom(seed);
			this.show = TestShows.create(SeatModelTests.this.shows, SeatModelTests.this.seats, HALL,
					new ShowClock(this.wall), SETTINGS, BUYERS);
		}

		List<String> run() {
			for (int step = 1; step <= STEPS; step++) {
				step(step);
			}
			checkTickets();
			return this.steps;
		}

		private void step(int step) {
			SeatService seats = SeatModelTests.this.seats;
			ShowSeats showSeats = this.show.seats();
			long now = showSeats.clock().nowMs();
			int buyerIndex = this.random.nextInt(BUYERS);
			UUID buyer = this.show.buyer(buyerIndex);
			String who = "buyer " + buyerIndex;
			int kind = this.random.nextInt(100);
			String what;
			Object expected;
			Object actual;
			if (kind < 35) {
				int seat = 1 + this.random.nextInt(HALL.seatCount());
				boolean fallback = this.random.nextInt(4) == 0;
				what = who + " holds seat " + seat + (fallback ? " with the fallback" : "");
				HoldOutcome outcome = seats.hold(showSeats, buyer, seat, fallback);
				UUID holdId = (outcome instanceof HoldOutcome.Held held) ? held.holdId() : UUID.randomUUID();
				expected = this.model.hold(buyer, seat, fallback, now, holdId);
				actual = outcome;
				if (outcome instanceof HoldOutcome.Held held) {
					this.given.computeIfAbsent(buyer, (key) -> new ArrayList<>()).add(new GivenHold(held.holdId(), held.seatId()));
				}
			}
			else if (kind < 45) {
				UUID holdId = anyHold(buyer);
				what = who + " extends " + describe(holdId);
				actual = seats.extend(showSeats, buyer, holdId);
				expected = this.model.extend(buyer, holdId, now);
			}
			else if (kind < 53) {
				UUID holdId = anyHold(buyer);
				what = who + " releases " + describe(holdId);
				actual = seats.release(showSeats, buyer, holdId);
				expected = this.model.release(buyer, holdId, now);
			}
			else if (kind < 68) {
				GivenHold hold = ownHold(buyer);
				boolean reuse = !this.payments.isEmpty() && !this.model.hasTicket(buyer) && this.random.nextInt(10) == 0;
				UUID payment = reuse ? this.payments.get(this.random.nextInt(this.payments.size())) : UUID.randomUUID();
				what = who + " pays for seat " + hold.seatId() + " with " + describe(hold.holdId())
						+ (reuse ? " and a payment that already has a ticket" : "");
				actual = sell(showSeats, hold, buyer, payment);
				expected = this.model.sell(hold.holdId(), hold.seatId(), buyer, payment, now);
				if (actual instanceof SeatModel.Ticket) {
					this.payments.add(payment);
				}
			}
			else if (kind < 83) {
				int range = this.random.nextInt(10);
				long ms = (range < 5) ? this.random.nextLong(5_001)
						: (range < 8) ? 5_000 + this.random.nextLong(55_001) : 60_000 + this.random.nextLong(70_001);
				what = "show time +" + ms + " ms";
				this.wall.advanceMs(ms);
				actual = "ok";
				expected = "ok";
			}
			else if (kind < 93) {
				what = "sweep";
				actual = seats.sweep(showSeats);
				expected = this.model.sweep(now);
			}
			else {
				what = "best free seat";
				OptionalInt best = seats.bestFreeSeat(showSeats);
				actual = best.isPresent() ? best.getAsInt() : "none";
				Integer modelBest = this.model.bestFreeSeat(now);
				expected = (modelBest != null) ? modelBest : "none";
			}
			this.steps.add("step " + step + " at " + now + " ms: " + what + " -> " + actual);
			check(step, "the answer", expected, actual);
			check(step, "the seats", this.model.rows(), TestShows.seats(SeatModelTests.this.jdbc, this.show.id()));
			List<SeatModel.Change> changes = showSeats.changes()
				.since(this.cursor)
				.stream()
				.map((change) -> new SeatModel.Change(change.showTimeMs(), change.seatId(), change.state()))
				.toList();
			this.cursor = showSeats.changes().cursor();
			check(step, "the new seat changes", this.model.takeChanges(), changes);
			check(step, "triedTakenSeats", this.model.triedTakenSeats(), showSeats.triedTakenSeats());
			check(step, "races", 0L, showSeats.races());
			check(step, "secondTicketsRefused", 0L, showSeats.secondTicketsRefused());
			if (kind >= 53 && kind < 68) {
				checkTickets();
			}
		}

		/** The sale, as a model ticket, {@link Sale.HoldGone} or the reason it was refused. */
		private Object sell(ShowSeats showSeats, GivenHold hold, UUID buyer, UUID payment) {
			try {
				Sale sale = SeatModelTests.this.seats.sell(showSeats, hold.holdId(), hold.seatId(), buyer, payment);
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

		private void checkTickets() {
			List<SeatModel.Ticket> tickets = TestShows.tickets(SeatModelTests.this.jdbc, this.show.id())
				.stream()
				.map((row) -> new SeatModel.Ticket(row.seatId(), row.buyerId(), row.paymentId(), row.issuedAtMs()))
				.toList();
			check(STEPS, "the tickets", this.model.tickets(), tickets);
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

		private void check(int step, String what, @Nullable Object expected, @Nullable Object actual) {
			if (!Objects.equals(expected, actual)) {
				throw new AssertionError("Sequence seed " + this.seed + " (rerun it with -Dseatrush.seed=" + this.seed
						+ "), step " + step + ": the engine and the model disagree on " + what + ".\n  model:    "
						+ expected + "\n  engine:   " + actual + "\nSteps:\n  " + String.join("\n  ", this.steps));
			}
		}

	}

}
