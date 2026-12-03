package dev.seatrush.engine.payments;

/**
 * The money part of a show's end-of-show check (ARCHITECTURE.md 6.6), from comparing Pretend Bank's
 * ledger with the engine's.
 * @param charges the bank's charges in the show, refunded ones included, voids not
 * @param tickets tickets issued
 * @param refunds charges the bank refunded
 * @param chargedTwice buyers whose net charges (charges less refunds) exceed the price times their
 * tickets
 * @param chargesWithoutTicketOrRefund charges with neither a ticket nor a refund
 * @param ticketsWithoutOneCharge tickets without exactly one net charge at the price
 */
public record MoneyCheckResult(long charges, long tickets, long refunds, long chargedTwice,
		long chargesWithoutTicketOrRefund, long ticketsWithoutOneCharge) {

	/** Whether every count that must be 0 is 0. */
	public boolean clean() {
		return this.chargedTwice == 0 && this.chargesWithoutTicketOrRefund == 0 && this.ticketsWithoutOneCharge == 0;
	}

	/** Two shows' results added up. */
	public MoneyCheckResult plus(MoneyCheckResult other) {
		return new MoneyCheckResult(this.charges + other.charges, this.tickets + other.tickets,
				this.refunds + other.refunds, this.chargedTwice + other.chargedTwice,
				this.chargesWithoutTicketOrRefund + other.chargesWithoutTicketOrRefund,
				this.ticketsWithoutOneCharge + other.ticketsWithoutOneCharge);
	}

	@Override
	public String toString() {
		return "charges=" + this.charges + " tickets=" + this.tickets + " refunds=" + this.refunds + " chargedTwice="
				+ this.chargedTwice + " chargesWithoutTicketOrRefund=" + this.chargesWithoutTicketOrRefund
				+ " ticketsWithoutOneCharge=" + this.ticketsWithoutOneCharge;
	}

}
