package dev.seatrush.engine.seats;

/** What a hold extension ended with ({@link SeatService#extend}). */
public sealed interface ExtendOutcome {

	/** The hold now lasts until {@code heldUntilMs} of show time. */
	record Extended(long heldUntilMs, int extensionsLeft) implements ExtendOutcome {
	}

	/** The hold has used all its extensions ({@code no_extensions_left}). */
	record NoExtensionsLeft() implements ExtendOutcome {
	}

	/**
	 * The buyer has no such hold with time left ({@code hold_expired}): it ran out, was released,
	 * swept, taken by another buyer once it ran out, or sold, or it never was this buyer's.
	 */
	record HoldExpired() implements ExtendOutcome {
	}

}
