package dev.seatrush.engine.seats;

/** What the sale step of {@code settle()} ended with ({@link SeatService#sell}). */
public sealed interface Sale {

	/** The seat is sold and the ticket issued. */
	record Sold(Ticket ticket) implements Sale {
	}

	/**
	 * The hold is gone: it ran out and was swept or taken by another buyer, or it was released.
	 * Nothing changed; {@code settle()} takes the refund path (6.4).
	 */
	record HoldGone() implements Sale {
	}

}
