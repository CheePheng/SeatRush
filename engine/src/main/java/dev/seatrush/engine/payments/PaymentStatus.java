package dev.seatrush.engine.payments;

import java.util.Locale;

/**
 * A payment's state (ARCHITECTURE.md 6.4). States only move forward: {@code PENDING -> UNKNOWN};
 * {@code PENDING | UNKNOWN -> CAPTURED | REFUND_DUE | CANCELLED}; {@code REFUND_DUE -> REFUNDED}.
 */
public enum PaymentStatus {

	/** Recorded; the bank has not answered. */
	PENDING,

	/** The bank call timed out or failed. */
	UNKNOWN,

	/** Charged, and the ticket issued. */
	CAPTURED,

	/** Charged, but the hold was lost (or the ticket refused): the charge is being refunded. */
	REFUND_DUE,

	/** Charged and refunded. */
	REFUNDED,

	/** The bank never charged it, and its key is voided. */
	CANCELLED;

	/** Whether the bank may still charge it, or has charged it without the engine knowing. */
	public boolean open() {
		return this == PENDING || this == UNKNOWN;
	}

	/** The name in API payloads, such as {@code captured}. */
	public String apiName() {
		return name().toLowerCase(Locale.ROOT);
	}

}
