package dev.seatrush.engine.seats;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;

import dev.seatrush.engine.show.ShowClock;
import org.jspecify.annotations.Nullable;

/**
 * What the engine keeps in memory about one show's seats (ARCHITECTURE.md 7, "Elsewhere"): its
 * clock, its stream of seat changes, its counters, and for each seat the newest hold that
 * committed, with the time taken just before its commit. The seats themselves live in PostgreSQL.
 * {@link SeatService#open} makes one.
 */
public final class ShowSeats {

	/**
	 * A hold that committed: which one, and {@link System#nanoTime()} just before its commit.
	 */
	record CommittedHold(UUID holdId, long atNanos) {
	}

	private final UUID showId;

	private final Hall hall;

	private final ShowClock clock;

	private final SeatSettings settings;

	private final SeatChanges changes = new SeatChanges();

	/** Indexed by seat id: the newest hold that committed on that seat. */
	private final AtomicReferenceArray<@Nullable CommittedHold> holds;

	private final LongAdder races = new LongAdder();

	private final LongAdder triedTakenSeats = new LongAdder();

	private final LongAdder secondTicketsRefused = new LongAdder();

	/** Payments a request retried: the same key again, or another key for the hold's payment (M4). */
	private final Set<UUID> retriedPayments = ConcurrentHashMap.newKeySet();

	ShowSeats(UUID showId, Hall hall, ShowClock clock, SeatSettings settings) {
		this.showId = showId;
		this.hall = hall;
		this.clock = clock;
		this.settings = settings;
		this.holds = new AtomicReferenceArray<>(hall.seatCount() + 1);
	}

	public UUID showId() {
		return this.showId;
	}

	public Hall hall() {
		return this.hall;
	}

	public ShowClock clock() {
		return this.clock;
	}

	public SeatSettings settings() {
		return this.settings;
	}

	/** This show's seat changes, and nobody else's. */
	public SeatChanges changes() {
		return this.changes;
	}

	/** Failed hold attempts whose seat was taken after they started: a lower bound (6.3, {@link LostAttempt}). */
	public long races() {
		return this.races.sum();
	}

	/** Every other failed hold attempt: the seat was someone else's when it started (6.3). */
	public long triedTakenSeats() {
		return this.triedTakenSeats.sum();
	}

	/** Tickets the database refused because the seat already had one: layer 2 at work (6.5). */
	public long secondTicketsRefused() {
		return this.secondTicketsRefused.sum();
	}

	/**
	 * Payments that a pay request retried, each counted once ({@code paymentsRetried}, ARCHITECTURE.md
	 * 6.6): a request with the key of an earlier one, or with another key for a hold whose payment
	 * exists. A replay of a stored answer is not a retry.
	 */
	public long paymentsRetried() {
		return this.retriedPayments.size();
	}

	/** Counts a retry of the payment, once per payment. */
	public void countPaymentRetried(UUID paymentId) {
		this.retriedPayments.add(paymentId);
	}

	void countRace() {
		this.races.increment();
	}

	void countTriedTakenSeat() {
		this.triedTakenSeats.increment();
	}

	void countSecondTicketRefused() {
		this.secondTicketsRefused.increment();
	}

	void recordHold(int seatId, UUID holdId, long atNanos) {
		this.holds.set(seatId, new CommittedHold(holdId, atNanos));
	}

	@Nullable CommittedHold lastHold(int seatId) {
		return this.holds.get(seatId);
	}

}
