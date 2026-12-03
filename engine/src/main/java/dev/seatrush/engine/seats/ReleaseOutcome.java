package dev.seatrush.engine.seats;

/** What releasing a hold ended with ({@link SeatService#release}). */
public sealed interface ReleaseOutcome {

	/** The seat is free again. */
	record Released(int seatId) implements ReleaseOutcome {
	}

	/** The buyer holds no such seat any more: it was swept, taken once it ran out, or sold. */
	record HoldExpired() implements ReleaseOutcome {
	}

	/**
	 * The hold has a payment {@code PENDING} or {@code UNKNOWN} ({@code payment_in_progress}, 6.3):
	 * the seat stays held, so that a charge the bank may already have taken can still buy it.
	 */
	record PaymentInProgress() implements ReleaseOutcome {
	}

}
