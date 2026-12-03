package dev.seatrush.engine.payments;

import java.util.Locale;

/** Why a charge is refunded instead of buying the seat (ARCHITECTURE.md 6.4, D20). */
public enum RefundReason {

	/** The hold was gone when the charge was settled: it ran out, was released, or its show ended. */
	HOLD_LOST,

	/** The database refused the ticket because another payment's ticket holds the seat (layer 2). */
	SEAT_HAS_TICKET,

	/** The database refused the ticket because the buyer already has one from another payment. */
	BUYER_HAS_TICKET;

	/** The name in the database, such as {@code hold_lost}. */
	public String dbName() {
		return name().toLowerCase(Locale.ROOT);
	}

	static RefundReason of(String name) {
		return valueOf(name.toUpperCase(Locale.ROOT));
	}

}
