package dev.seatrush.engine.seats;

import java.util.UUID;

/**
 * What a hold attempt ended with ({@link SeatService#hold}). Section 5 of ARCHITECTURE.md maps
 * them to the API: {@code 201}, {@code already_holding}, {@code seat_taken} and {@code sold_out}.
 */
public sealed interface HoldOutcome {

	/**
	 * The seat is the buyer's until {@code heldUntilMs} of show time.
	 * @param fellBack whether this is the best free seat left instead of the seat asked for
	 */
	record Held(UUID holdId, int seatId, long heldUntilMs, int extensionsLeft, boolean fellBack)
			implements HoldOutcome {
	}

	/**
	 * The buyer already holds a seat, and holds one at a time; or has a ticket, and holds none then
	 * (since M4's second review: a buyer whose held seat a callback or the reconciler had sold was
	 * given a second seat).
	 */
	record AlreadyHolding() implements HoldOutcome {
	}

	/**
	 * Another buyer holds or bought the seat (and, with the fallback, every free seat was taken
	 * while the request ran).
	 * @param nextBest the best free seat left
	 * @param attempt how the attempt at the seat asked for lost
	 */
	record SeatTaken(int nextBest, LostAttempt attempt) implements HoldOutcome {
	}

	/**
	 * No seat is free: every seat is held, with time left on its hold, or sold.
	 * @param attempt how the attempt at the seat asked for lost
	 */
	record SoldOut(LostAttempt attempt) implements HoldOutcome {
	}

}
