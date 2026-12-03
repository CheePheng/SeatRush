package dev.seatrush.engine.show;

/** How a buyer's show ended for them ({@code buyers.outcome}, V6's {@code buyers_outcome}). */
public enum BuyerOutcome {

	/** Bought a ticket. */
	TICKET("ticket"),

	/** Every seat went before they could get one: in the queue, or choosing. */
	SOLD_OUT("sold_out"),

	/** A bot whose three attempts at seats all failed. */
	GAVE_UP("gave_up"),

	/** Their turn ran out before they held a seat, so their place went to the next buyer. */
	TURN_LOST("turn_lost"),

	/** A bot whose payment found its hold gone. */
	HOLD_LOST("hold_lost"),

	/** The show stopped its bots (3:00 after the doors opened) or ended before this buyer finished. */
	STOPPED("stopped"),

	/** The visitor left the show (M5). */
	LEFT("left");

	private final String dbName;

	BuyerOutcome(String dbName) {
		this.dbName = dbName;
	}

	public String dbName() {
		return this.dbName;
	}

}
