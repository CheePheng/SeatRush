package dev.seatrush.engine.seats;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.jspecify.annotations.Nullable;

/**
 * What the seat rules of ARCHITECTURE.md 6.3 and 6.4 (step 3) say should happen, in plain Java,
 * one step at a time, for {@code SeatModelTests}. Steps run one after another, so no attempt is
 * ever a race: every failed attempt at a seat is a try at a taken seat.
 */
final class SeatModel {

	/** A seat, with the same fields as its row. */
	static final class Seat {

		final int id;

		final int rank;

		SeatState status = SeatState.FREE;

		@Nullable UUID holdId;

		@Nullable UUID heldBy;

		@Nullable Long heldUntilMs;

		int extensions;

		@Nullable UUID soldTo;

		Seat(int id, int rank) {
			this.id = id;
			this.rank = rank;
		}

		TestShows.SeatRow row() {
			return new TestShows.SeatRow(this.id, this.status, this.holdId, this.heldBy, this.heldUntilMs,
					this.extensions, this.soldTo);
		}

	}

	/** A seat change the step should put into the stream. */
	record Change(long showTimeMs, int seatId, SeatState state) {
	}

	/** A ticket the model has issued. */
	record Ticket(int seatId, UUID buyerId, UUID paymentId, long issuedAtMs) {
	}

	private final Seat[] seats;

	private final SeatSettings settings;

	private final Map<Integer, Ticket> tickets = new HashMap<>();

	private final Set<UUID> buyersWithTickets = new HashSet<>();

	private final Set<UUID> payments = new HashSet<>();

	private final List<Change> changes = new ArrayList<>();

	private long triedTakenSeats;

	SeatModel(Hall hall, SeatSettings settings) {
		this.settings = settings;
		int[] ranks = hall.bestRanks();
		this.seats = new Seat[hall.seatCount() + 1];
		for (int seat = 1; seat <= hall.seatCount(); seat++) {
			this.seats[seat] = new Seat(seat, ranks[seat]);
		}
	}

	/**
	 * A hold. For {@link HoldOutcome.Held}, the hold id is not known yet: the caller passes the one
	 * the engine made to {@link #take} through {@code holdId}.
	 */
	HoldOutcome hold(UUID buyerId, int seatId, boolean fallback, long now, UUID holdId) {
		for (Seat seat : seats()) {
			if (seat.status == SeatState.HELD && buyerId.equals(seat.heldBy) && seat.heldUntilMs <= now) {
				free(seat, now);
			}
		}
		// One seat at a time, and none once the buyer has a ticket (since M4's second review): nothing
		// changes, and the attempt is not counted.
		if (holdsASeat(buyerId) || hasTicket(buyerId)) {
			return new HoldOutcome.AlreadyHolding();
		}
		Seat target = this.seats[seatId];
		long heldUntil = now + this.settings.holdMs();
		int extensionsLeft = this.settings.maxExtensions();
		if (freeAt(target, now)) {
			take(target, buyerId, holdId, now);
			return new HoldOutcome.Held(holdId, seatId, heldUntil, extensionsLeft, false);
		}
		this.triedTakenSeats++;
		LostAttempt lost = new LostAttempt(false, target.status, target.heldBy);
		Seat best = bestFree(now);
		if (fallback && best != null) {
			take(best, buyerId, holdId, now);
			return new HoldOutcome.Held(holdId, best.id, heldUntil, extensionsLeft, best.id != seatId);
		}
		return (best != null) ? new HoldOutcome.SeatTaken(best.id, lost) : new HoldOutcome.SoldOut(lost);
	}

	ExtendOutcome extend(UUID buyerId, UUID holdId, long now) {
		Seat seat = heldSeat(buyerId, holdId);
		if (seat == null || seat.heldUntilMs <= now) {
			return new ExtendOutcome.HoldExpired();
		}
		if (seat.extensions >= this.settings.maxExtensions()) {
			return new ExtendOutcome.NoExtensionsLeft();
		}
		seat.heldUntilMs = seat.heldUntilMs + this.settings.holdMs();
		seat.extensions++;
		return new ExtendOutcome.Extended(seat.heldUntilMs, this.settings.maxExtensions() - seat.extensions);
	}

	ReleaseOutcome release(UUID buyerId, UUID holdId, long now) {
		Seat seat = heldSeat(buyerId, holdId);
		if (seat == null) {
			return new ReleaseOutcome.HoldExpired();
		}
		free(seat, now);
		return new ReleaseOutcome.Released(seat.id);
	}

	List<Integer> sweep(long now) {
		List<Integer> freed = new ArrayList<>();
		for (Seat seat : seats()) {
			if (seat.status == SeatState.HELD && seat.heldUntilMs <= now) {
				free(seat, now);
				freed.add(seat.id);
			}
		}
		return freed;
	}

	/**
	 * The sale step. Returns the ticket issued, {@link Sale.HoldGone}, or the reason the database
	 * refuses the ticket; nothing changes then, since the sale rolls back.
	 */
	Object sell(UUID holdId, int seatId, UUID buyerId, UUID paymentId, long now) {
		Seat seat = this.seats[seatId];
		if (seat.status != SeatState.HELD || !holdId.equals(seat.holdId)) {
			return new Sale.HoldGone();
		}
		if (this.tickets.containsKey(seatId)) {
			return TicketRefusedException.Reason.SEAT_HAS_TICKET;
		}
		if (this.buyersWithTickets.contains(buyerId)) {
			return TicketRefusedException.Reason.BUYER_HAS_TICKET;
		}
		if (this.payments.contains(paymentId)) {
			return TicketRefusedException.Reason.PAYMENT_HAS_TICKET;
		}
		seat.status = SeatState.SOLD;
		seat.soldTo = buyerId;
		Ticket ticket = new Ticket(seatId, buyerId, paymentId, now);
		this.tickets.put(seatId, ticket);
		this.buyersWithTickets.add(buyerId);
		this.payments.add(paymentId);
		this.changes.add(new Change(now, seatId, SeatState.SOLD));
		return ticket;
	}

	/** The best free seat: free, or held with the hold run out. */
	@Nullable Integer bestFreeSeat(long now) {
		Seat best = bestFree(now);
		return (best != null) ? best.id : null;
	}

	boolean hasTicket(UUID buyerId) {
		return this.buyersWithTickets.contains(buyerId);
	}

	/** The seat the buyer holds with this hold and time left at {@code now}: what a pay request locks (6.4). */
	@Nullable Seat heldWithTimeLeft(UUID holdId, UUID buyerId, long now) {
		Seat seat = heldSeat(buyerId, holdId);
		return (seat != null && seat.heldUntilMs > now) ? seat : null;
	}

	/** The end of the hold, if its seat is still held for it, run out or not ({@code HELD_UNTIL}, 6.4). */
	@Nullable Long heldUntilOfHold(UUID holdId) {
		return seats().stream()
			.filter((seat) -> seat.status == SeatState.HELD && holdId.equals(seat.holdId))
			.map((seat) -> seat.heldUntilMs)
			.findFirst()
			.orElse(null);
	}

	/** Whether the buyer holds a seat with this hold. */
	boolean holds(UUID buyerId, UUID holdId) {
		return heldSeat(buyerId, holdId) != null;
	}

	List<TestShows.SeatRow> rows() {
		return seats().stream().map(Seat::row).toList();
	}

	List<Ticket> tickets() {
		return this.tickets.values().stream().sorted(Comparator.comparingInt(Ticket::seatId)).toList();
	}

	/** The changes since the last call. */
	List<Change> takeChanges() {
		List<Change> taken = List.copyOf(this.changes);
		this.changes.clear();
		return taken;
	}

	long triedTakenSeats() {
		return this.triedTakenSeats;
	}

	private void take(Seat seat, UUID buyerId, UUID holdId, long now) {
		seat.status = SeatState.HELD;
		seat.holdId = holdId;
		seat.heldBy = buyerId;
		seat.heldUntilMs = now + this.settings.holdMs();
		seat.extensions = 0;
		this.changes.add(new Change(now, seat.id, SeatState.HELD));
	}

	/** As the sweep, a release and the buyer's own expired hold do it: the extensions stay. */
	private void free(Seat seat, long now) {
		seat.status = SeatState.FREE;
		seat.holdId = null;
		seat.heldBy = null;
		seat.heldUntilMs = null;
		this.changes.add(new Change(now, seat.id, SeatState.FREE));
	}

	private static boolean freeAt(Seat seat, long now) {
		return seat.status == SeatState.FREE || (seat.status == SeatState.HELD && seat.heldUntilMs <= now);
	}

	private boolean holdsASeat(UUID buyerId) {
		return seats().stream().anyMatch((seat) -> seat.status == SeatState.HELD && buyerId.equals(seat.heldBy));
	}

	private @Nullable Seat heldSeat(UUID buyerId, UUID holdId) {
		return seats().stream()
			.filter((seat) -> seat.status == SeatState.HELD && holdId.equals(seat.holdId) && buyerId.equals(seat.heldBy))
			.findFirst()
			.orElse(null);
	}

	private @Nullable Seat bestFree(long now) {
		return seats().stream()
			.filter((seat) -> freeAt(seat, now))
			.min(Comparator.comparingInt((Seat seat) -> seat.rank))
			.orElse(null);
	}

	private List<Seat> seats() {
		List<Seat> all = new ArrayList<>(this.seats.length - 1);
		for (int seat = 1; seat < this.seats.length; seat++) {
			all.add(this.seats[seat]);
		}
		return all;
	}

}
