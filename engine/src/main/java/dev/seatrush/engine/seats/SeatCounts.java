package dev.seatrush.engine.seats;

/**
 * A show's seats counted at one show time ({@link SeatService#counts}).
 * @param free free, or held with the hold run out: what a hold can take now, and what the gate counts
 * (ARCHITECTURE.md 6.2)
 * @param held held, with time left on the hold
 * @param sold sold
 */
public record SeatCounts(int free, int held, int sold) {

	public int seats() {
		return this.free + this.held + this.sold;
	}

	/** Every seat is sold. */
	public boolean soldOut() {
		return this.free == 0 && this.held == 0;
	}

}
