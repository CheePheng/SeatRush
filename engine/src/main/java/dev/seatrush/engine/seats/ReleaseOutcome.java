package dev.seatrush.engine.seats;

/**
 * What releasing a hold ended with ({@link SeatService#release}). From M3, a release is also
 * refused while the hold has a payment {@code PENDING} or {@code UNKNOWN} (6.3).
 */
public sealed interface ReleaseOutcome {

	/** The seat is free again. */
	record Released(int seatId) implements ReleaseOutcome {
	}

	/** The buyer holds no such seat any more: it was swept, taken once it ran out, or sold. */
	record HoldExpired() implements ReleaseOutcome {
	}

}
