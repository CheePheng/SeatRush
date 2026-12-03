package dev.seatrush.engine.seats;

import org.springframework.dao.DuplicateKeyException;

/**
 * The database refused a ticket: one of the unique constraints of {@code tickets} (layer 2 of
 * ARCHITECTURE.md 6.5). The sale's transaction rolls back, so the seat keeps the state it had, and
 * {@code settle()} decides from the reason what happened (6.4).
 */
public final class TicketRefusedException extends RuntimeException {

	/** Which constraint refused the ticket. */
	public enum Reason {

		/** {@code tickets_one_per_seat}: another payment's ticket holds the seat. Counted as {@code secondTicketsRefused}. */
		SEAT_HAS_TICKET("tickets_one_per_seat"),

		/** {@code tickets_one_per_buyer}: the buyer already has a ticket from another payment. */
		BUYER_HAS_TICKET("tickets_one_per_buyer"),

		/** {@code tickets_one_per_payment}: this payment already has its ticket. */
		PAYMENT_HAS_TICKET("tickets_one_per_payment");

		private final String constraint;

		Reason(String constraint) {
			this.constraint = constraint;
		}

		/** The constraint's name in the schema (V2). */
		public String constraint() {
			return this.constraint;
		}

	}

	private final Reason reason;

	TicketRefusedException(Reason reason, DuplicateKeyException cause) {
		super("The database refused the ticket (" + reason.constraint() + ")", cause);
		this.reason = reason;
	}

	public Reason reason() {
		return this.reason;
	}

}
