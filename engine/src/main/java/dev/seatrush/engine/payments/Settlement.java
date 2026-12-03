package dev.seatrush.engine.payments;

import dev.seatrush.engine.seats.Ticket;

/**
 * Where a payment stands after {@link PaymentService#settle}, {@link PaymentService#cancel} or a
 * refund (ARCHITECTURE.md 6.4). A path that finds the payment already settled gets its outcome as
 * it stands, and changes nothing.
 */
public sealed interface Settlement {

	/** The payment as it stands. */
	Payment payment();

	/** Charged, and the ticket issued. */
	record Captured(Payment payment, Ticket ticket) implements Settlement {
	}

	/** Charged, but the seat could not be sold: the charge is being refunded. */
	record RefundDue(Payment payment) implements Settlement {
	}

	/** Charged and refunded. */
	record Refunded(Payment payment) implements Settlement {
	}

	/** The bank never charged it, and its key is voided. */
	record Cancelled(Payment payment) implements Settlement {
	}

	/** Still {@code PENDING} or {@code UNKNOWN}: no path has settled it yet. */
	record Open(Payment payment) implements Settlement {
	}

}
