package dev.seatrush.engine.seats;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

import org.jspecify.annotations.Nullable;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A crowd of buyers booking seats in one show at once, each on its own virtual thread: the load of
 * the concurrency test (ARCHITECTURE.md Section 12). Every buyer starts at the same moment, the
 * hardest case for the seats' row locks. Each one's plan comes from the seed: how many seats to
 * try, which ones (front and centre are popular), whether to use the fallback, and, once a seat is
 * held, whether to pay at once, pay after thinking (often past the hold's end), extend then pay,
 * release and try again, or walk away and let the hold run out. After a failed attempt a buyer
 * waits up to a hold length before the next, so seats keep changing hands as holds run out, are
 * swept and are taken again. The seed fixes the plans, not which thread wins a race.
 */
final class Crowd {

	/** The booking steps a crowd uses: the engine's, or the deliberately broken path's. */
	interface Booking {

		HoldOutcome hold(ShowSeats show, UUID buyerId, int seatId, boolean fallback);

		ExtendOutcome extend(ShowSeats show, UUID buyerId, UUID holdId);

		ReleaseOutcome release(ShowSeats show, UUID buyerId, UUID holdId);

		Sale sell(ShowSeats show, UUID holdId, int seatId, UUID buyerId, UUID paymentId);

		/** A stand-in payment for a sale: since V3 a ticket refers to its payment. */
		UUID payment(ShowSeats show, UUID buyerId, UUID holdId, int seatId);

	}

	/** What the crowd did, counted as it happened. */
	static final class Tally {

		final LongAdder held = new LongAdder();

		final LongAdder fellBack = new LongAdder();

		final LongAdder seatTaken = new LongAdder();

		final LongAdder soldOut = new LongAdder();

		final LongAdder alreadyHolding = new LongAdder();

		final LongAdder extended = new LongAdder();

		final LongAdder released = new LongAdder();

		final LongAdder walkedAway = new LongAdder();

		/** Sales tried after the hold's end, swept or not. */
		final LongAdder paidLate = new LongAdder();

		final LongAdder sold = new LongAdder();

		final LongAdder holdGone = new LongAdder();

		final LongAdder refused = new LongAdder();

		@Override
		public String toString() {
			return "held=" + this.held + " fellBack=" + this.fellBack + " seatTaken=" + this.seatTaken + " soldOut="
					+ this.soldOut + " alreadyHolding=" + this.alreadyHolding + " extended=" + this.extended
					+ " released=" + this.released + " walkedAway=" + this.walkedAway + " paidLate=" + this.paidLate
					+ " sold=" + this.sold + " holdGone=" + this.holdGone + " refused=" + this.refused;
		}

	}

	private Crowd() {
	}

	/** The engine's booking steps, with stand-in payments written through {@code jdbc}. */
	static Booking engine(SeatService seats, JdbcClient jdbc) {
		return new Booking() {

			@Override
			public HoldOutcome hold(ShowSeats show, UUID buyerId, int seatId, boolean fallback) {
				return seats.hold(show, buyerId, seatId, fallback);
			}

			@Override
			public ExtendOutcome extend(ShowSeats show, UUID buyerId, UUID holdId) {
				return seats.extend(show, buyerId, holdId);
			}

			@Override
			public ReleaseOutcome release(ShowSeats show, UUID buyerId, UUID holdId) {
				return seats.release(show, buyerId, holdId);
			}

			@Override
			public Sale sell(ShowSeats show, UUID holdId, int seatId, UUID buyerId, UUID paymentId) {
				return seats.sell(show, holdId, seatId, buyerId, paymentId);
			}

			@Override
			public UUID payment(ShowSeats show, UUID buyerId, UUID holdId, int seatId) {
				return TestShows.standInPayment(jdbc, show.showId(), buyerId, holdId, seatId);
			}

		};
	}

	/**
	 * Lets every buyer loose at once and waits for all of them.
	 * @throws AssertionError if a buyer's thread failed, or the crowd is not done within 5 minutes
	 */
	static Tally run(ShowSeats show, List<UUID> buyers, Booking booking, long seed) throws InterruptedException {
		Tally tally = new Tally();
		int[] seatByRank = seatsByRank(show.hall());
		SplittableRandom plans = new SplittableRandom(seed);
		CountDownLatch go = new CountDownLatch(1);
		AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
		List<Thread> threads = new ArrayList<>(buyers.size());
		for (UUID buyer : buyers) {
			SplittableRandom plan = plans.split();
			threads.add(Thread.ofVirtual().start(() -> {
				try {
					go.await();
					buy(show, buyer, booking, plan, seatByRank, tally);
				}
				catch (Throwable ex) {
					failure.compareAndSet(null, ex);
				}
			}));
		}
		go.countDown();
		long deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos();
		for (Thread thread : threads) {
			long left = deadline - System.nanoTime();
			if (left <= 0 || !thread.join(Duration.ofNanos(left))) {
				throw new AssertionError("The crowd was not done within 5 minutes");
			}
		}
		Throwable failed = failure.get();
		if (failed != null) {
			throw new AssertionError("A buyer's thread failed", failed);
		}
		return tally;
	}

	private static void buy(ShowSeats show, UUID buyer, Booking booking, SplittableRandom plan, int[] seatByRank,
			Tally tally) throws InterruptedException {
		long holdMs = show.settings().holdMs();
		int attempts = 1 + plan.nextInt(3);
		for (int attempt = 0; attempt < attempts; attempt++) {
			if (attempt > 0) {
				think(show, plan.nextLong(holdMs + 1));
			}
			int seat = seatByRank[popularRank(plan, seatByRank.length - 1)];
			boolean fallback = plan.nextInt(10) == 0;
			HoldOutcome outcome = booking.hold(show, buyer, seat, fallback);
			if (!(outcome instanceof HoldOutcome.Held held)) {
				switch (outcome) {
					case HoldOutcome.SeatTaken _ -> tally.seatTaken.increment();
					case HoldOutcome.SoldOut _ -> tally.soldOut.increment();
					case HoldOutcome.AlreadyHolding _ -> tally.alreadyHolding.increment();
					case HoldOutcome.Held _ -> throw new IllegalStateException();
				}
				continue;
			}
			tally.held.increment();
			if (held.fellBack()) {
				tally.fellBack.increment();
			}
			int next = plan.nextInt(100);
			if (next < 30) {
				pay(show, buyer, booking, held, tally);
				return;
			}
			if (next < 60) {
				think(show, plan.nextLong(2 * holdMs + 1));
				pay(show, buyer, booking, held, tally);
				return;
			}
			if (next < 75) {
				if (booking.extend(show, buyer, held.holdId()) instanceof ExtendOutcome.Extended) {
					tally.extended.increment();
				}
				think(show, plan.nextLong(2 * holdMs + 1));
				pay(show, buyer, booking, held, tally);
				return;
			}
			if (next < 90) {
				if (booking.release(show, buyer, held.holdId()) instanceof ReleaseOutcome.Released) {
					tally.released.increment();
				}
				continue;
			}
			tally.walkedAway.increment();
			return;
		}
	}

	private static void pay(ShowSeats show, UUID buyer, Booking booking, HoldOutcome.Held held, Tally tally) {
		if (show.clock().nowMs() >= held.heldUntilMs()) {
			tally.paidLate.increment();
		}
		try {
			UUID payment = booking.payment(show, buyer, held.holdId(), held.seatId());
			Sale sale = booking.sell(show, held.holdId(), held.seatId(), buyer, payment);
			if (sale instanceof Sale.Sold) {
				tally.sold.increment();
			}
			else {
				tally.holdGone.increment();
			}
		}
		catch (TicketRefusedException ex) {
			tally.refused.increment();
		}
	}

	private static void think(ShowSeats show, long showMs) throws InterruptedException {
		show.clock().awaitShowTime(show.clock().nowMs() + showMs);
	}

	/** A rank from 1 to {@code seats}, the best ranks far more often than the worst. */
	private static int popularRank(SplittableRandom plan, int seats) {
		double u = plan.nextDouble();
		return 1 + (int) (seats * u * u);
	}

	/** Index: rank; value: the seat with that rank. Index 0 is unused. */
	private static int[] seatsByRank(Hall hall) {
		int[] ranks = hall.bestRanks();
		int[] seats = new int[ranks.length];
		for (int seat = 1; seat < ranks.length; seat++) {
			seats[ranks[seat]] = seat;
		}
		return seats;
	}

}
