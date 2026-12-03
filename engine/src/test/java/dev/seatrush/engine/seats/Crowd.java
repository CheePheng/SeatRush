package dev.seatrush.engine.seats;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

import dev.seatrush.engine.payments.FaultyBank;
import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.payments.PaymentRequest;
import dev.seatrush.engine.payments.PaymentService;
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
 *
 * <p>How a buyer pays depends on the booking. The seat tests' and the broken path's use a stand-in
 * payment and the sale step; since M4 the concurrency test's buyers pay through
 * {@code PaymentService} ({@link #paying}), some staged to time out, some with their answer lost or
 * their call dropped, retrying with the same key. Each buyer's payment plan comes from a stream of
 * its own, apart from the seat plans, so a seed's seat plans are the same as before M4.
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

		/**
		 * Pays for a held seat. As the seat tests did before M4: a stand-in payment and the sale step,
		 * with no bank.
		 */
		default void pay(ShowSeats show, UUID buyerId, HoldOutcome.Held held, SplittableRandom plan, Tally tally)
				throws InterruptedException {
			try {
				UUID payment = payment(show, buyerId, held.holdId(), held.seatId());
				Sale sale = sell(show, held.holdId(), held.seatId(), buyerId, payment);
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

		/** Payments through PaymentService (M4): first requests, by how they were planned. */
		final LongAdder paid = new LongAdder();

		final LongAdder staged = new LongAdder();

		final LongAdder answerLost = new LongAdder();

		final LongAdder dropped = new LongAdder();

		/** {@code 202} answers, first requests and retries. */
		final LongAdder timedOut = new LongAdder();

		/** Requests with the same key after a {@code 202}. */
		final LongAdder retried = new LongAdder();

		/** Payments left open after a {@code 202}, for a callback or the reconciler. */
		final LongAdder leftOpen = new LongAdder();

		/** The same key again after a final answer: replays, each the stored answer. */
		final LongAdder replays = new LongAdder();

		/** {@code 409} answers with a refund: the charge went back. */
		final LongAdder refundedAnswers = new LongAdder();

		/** The tickets the {@code 201} answers named. */
		final java.util.Set<String> ticketsAnswered = java.util.concurrent.ConcurrentHashMap.newKeySet();

		@Override
		public String toString() {
			return "held=" + this.held + " fellBack=" + this.fellBack + " seatTaken=" + this.seatTaken + " soldOut="
					+ this.soldOut + " alreadyHolding=" + this.alreadyHolding + " extended=" + this.extended
					+ " released=" + this.released + " walkedAway=" + this.walkedAway + " paidLate=" + this.paidLate
					+ " sold=" + this.sold + " holdGone=" + this.holdGone + " refused=" + this.refused
					+ ((this.paid.sum() == 0) ? ""
							: " | paid=" + this.paid + " (staged " + this.staged + ", answer lost " + this.answerLost
									+ ", dropped " + this.dropped + ") timedOut=" + this.timedOut + " retried="
									+ this.retried + " leftOpen=" + this.leftOpen + " refundedAnswers="
									+ this.refundedAnswers + " replays=" + this.replays);
		}

	}

	private Crowd() {
	}

	/** The engine's booking steps, with stand-in payments written through {@code jdbc}. */
	static Booking engine(SeatService seats, @Nullable JdbcClient jdbc) {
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
				return TestShows.standInPayment(java.util.Objects.requireNonNull(jdbc), show.showId(), buyerId, holdId,
						seatId);
			}

		};
	}

	/**
	 * The engine's booking steps, paying through {@link PaymentService}, as the visitor and the bots
	 * do (M4). Each buyer's payment plan: 5 in 100 staged to time out (the bank answers after 6 s,
	 * the engine stops waiting at 4 s), 5 in 100 with the answer lost once the bank has charged, 3 in
	 * 100 dropped before the bank; after a {@code 202}, most retry with the same key (at once, or
	 * after up to a hold length), 1 in 10 never does; after a final answer, 1 in 10 sends the same key
	 * again and must get the same answer back.
	 */
	static Booking paying(SeatService seats, PaymentService payments, FaultyBank bank, int priceCoins) {
		Booking engine = engine(seats, null);
		return new Booking() {

			@Override
			public HoldOutcome hold(ShowSeats show, UUID buyerId, int seatId, boolean fallback) {
				return engine.hold(show, buyerId, seatId, fallback);
			}

			@Override
			public ExtendOutcome extend(ShowSeats show, UUID buyerId, UUID holdId) {
				return engine.extend(show, buyerId, holdId);
			}

			@Override
			public ReleaseOutcome release(ShowSeats show, UUID buyerId, UUID holdId) {
				return engine.release(show, buyerId, holdId);
			}

			@Override
			public Sale sell(ShowSeats show, UUID holdId, int seatId, UUID buyerId, UUID paymentId) {
				throw new UnsupportedOperationException("This crowd pays through PaymentService");
			}

			@Override
			public UUID payment(ShowSeats show, UUID buyerId, UUID holdId, int seatId) {
				throw new UnsupportedOperationException("This crowd pays through PaymentService");
			}

			@Override
			public void pay(ShowSeats show, UUID buyerId, HoldOutcome.Held held, SplittableRandom plan, Tally tally)
					throws InterruptedException {
				int kind = plan.nextInt(100);
				boolean staged = kind < 5;
				if (staged) {
					tally.staged.increment();
				}
				else if (kind < 10) {
					tally.answerLost.increment();
					bank.loseNextChargeAnswerOf(buyerId);
				}
				else if (kind < 13) {
					tally.dropped.increment();
					bank.dropNextChargeOf(buyerId);
				}
				tally.paid.increment();
				String key = UUID.randomUUID().toString();
				PaymentRequest request = new PaymentRequest(held.holdId(), priceCoins);
				PaymentAnswer answer = payments.pay(show, buyerId, key, request, staged);
				for (int retry = 0; answer.status() == 202 && retry < 3; retry++) {
					tally.timedOut.increment();
					int then = plan.nextInt(10);
					if (then == 0) {
						break;
					}
					if (then < 5) {
						think(show, plan.nextLong(show.settings().holdMs() + 1));
					}
					tally.retried.increment();
					answer = payments.pay(show, buyerId, key, request, false);
				}
				switch (answer.status()) {
					case 201 -> {
						tally.sold.increment();
						tally.ticketsAnswered.add(ticketId(answer.body()));
					}
					case 202 -> {
						tally.timedOut.increment();
						tally.leftOpen.increment();
					}
					case 409 -> {
						if (answer.body().contains("\"refund\"")) {
							tally.refundedAnswers.increment();
						}
						if (answer.body().contains("\"payment_refunded\"")) {
							tally.refused.increment();
						}
						else {
							tally.holdGone.increment();
						}
					}
					default -> throw new IllegalStateException("Unexpected payment answer " + answer);
				}
				if (answer.status() != 202 && plan.nextInt(10) == 0) {
					PaymentAnswer again = payments.pay(show, buyerId, key, request, false);
					if (!again.replayed() || again.status() != answer.status() || !again.body().equals(answer.body())) {
						throw new IllegalStateException("The same key after a final answer gave " + again + ", not " + answer);
					}
					tally.replays.increment();
				}
			}

		};
	}

	/** The ticket a {@code 201} names. */
	private static String ticketId(String body) {
		int at = body.indexOf("\"ticketId\":\"");
		if (at < 0) {
			throw new IllegalStateException("A 201 without a ticket: " + body);
		}
		int from = at + "\"ticketId\":\"".length();
		return body.substring(from, body.indexOf('"', from));
	}

	/**
	 * Lets every buyer loose at once and waits for all of them.
	 * @throws AssertionError if a buyer's thread failed, or the crowd is not done within 5 minutes
	 */
	static Tally run(ShowSeats show, List<UUID> buyers, Booking booking, long seed) throws InterruptedException {
		Tally tally = new Tally();
		int[] seatByRank = seatsByRank(show.hall());
		SplittableRandom plans = new SplittableRandom(seed);
		// The payment plans, a stream of their own: the seat plans stay as they were before M4.
		SplittableRandom payPlans = new SplittableRandom(seed ^ 0x9E3779B97F4A7C15L);
		CountDownLatch go = new CountDownLatch(1);
		AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
		List<Thread> threads = new ArrayList<>(buyers.size());
		for (UUID buyer : buyers) {
			SplittableRandom plan = plans.split();
			SplittableRandom payPlan = payPlans.split();
			threads.add(Thread.ofVirtual().start(() -> {
				try {
					go.await();
					buy(show, buyer, booking, plan, payPlan, seatByRank, tally);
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

	private static void buy(ShowSeats show, UUID buyer, Booking booking, SplittableRandom plan,
			SplittableRandom payPlan, int[] seatByRank, Tally tally) throws InterruptedException {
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
				pay(show, buyer, booking, held, payPlan, tally);
				return;
			}
			if (next < 60) {
				think(show, plan.nextLong(2 * holdMs + 1));
				pay(show, buyer, booking, held, payPlan, tally);
				return;
			}
			if (next < 75) {
				if (booking.extend(show, buyer, held.holdId()) instanceof ExtendOutcome.Extended) {
					tally.extended.increment();
				}
				think(show, plan.nextLong(2 * holdMs + 1));
				pay(show, buyer, booking, held, payPlan, tally);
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

	private static void pay(ShowSeats show, UUID buyer, Booking booking, HoldOutcome.Held held,
			SplittableRandom payPlan, Tally tally) throws InterruptedException {
		if (show.clock().nowMs() >= held.heldUntilMs()) {
			tally.paidLate.increment();
		}
		booking.pay(show, buyer, held, payPlan, tally);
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
