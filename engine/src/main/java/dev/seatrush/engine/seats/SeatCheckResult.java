package dev.seatrush.engine.seats;

/**
 * The seat part of a show's end-of-show check (ARCHITECTURE.md 6.6).
 * @param sold tickets issued
 * @param secondTicketsRefused tickets the database refused because the seat already had one, as
 * the sale code counted them (layer 2 acting means layer 1 failed)
 * @param seatsSoldWithoutTicket seats {@code SOLD} with no ticket
 * @param ticketsWithoutTheirSale tickets whose seat is not {@code SOLD} to the ticket's buyer
 * @param seatsWithTwoTickets seats with more than one ticket; only the broken-path test can make it
 * non-zero
 */
public record SeatCheckResult(long sold, long secondTicketsRefused, long seatsSoldWithoutTicket,
		long ticketsWithoutTheirSale, long seatsWithTwoTickets) {

	/** Seats sold without a ticket, plus tickets whose seat is not sold to their buyer. */
	public long seatLedgerMismatches() {
		return this.seatsSoldWithoutTicket + this.ticketsWithoutTheirSale;
	}

	/** Whether every count that must be 0 is 0. */
	public boolean clean() {
		return this.secondTicketsRefused == 0 && seatLedgerMismatches() == 0 && this.seatsWithTwoTickets == 0;
	}

	@Override
	public String toString() {
		return "sold=" + this.sold + " secondTicketsRefused=" + this.secondTicketsRefused + " seatLedgerMismatches="
				+ seatLedgerMismatches() + " (sold without a ticket " + this.seatsSoldWithoutTicket
				+ ", tickets without their sale " + this.ticketsWithoutTheirSale + ") seatsWithTwoTickets="
				+ this.seatsWithTwoTickets;
	}

}
