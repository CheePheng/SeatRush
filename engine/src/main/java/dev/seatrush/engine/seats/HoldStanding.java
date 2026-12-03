package dev.seatrush.engine.seats;

/**
 * A hold as the database has it at one moment ({@link SeatService#holdStanding}). A hold's time
 * running out does not end it by itself: until its seat is swept or taken, a payment open for it can
 * still buy the seat ({@code settle()}, ARCHITECTURE.md 6.4 step 3), on the callback and reconciler
 * paths too, which answer nobody.
 */
public enum HoldStanding {

	/** Its seat was sold with it: its buyer has the ticket. */
	SOLD,

	/**
	 * Its seat is still held with it, and a payment the bank may still charge ({@code PENDING} or
	 * {@code UNKNOWN}) is open for it: that payment can still buy the seat, the hold's time up or not.
	 */
	PAYING,

	/**
	 * Its seat is still held with it, and no payment is open for it. Once its time is up nothing can
	 * buy the seat with it: a new payment needs time left on the hold (6.4).
	 */
	HELD,

	/** Its seat is free, or another hold's: swept, taken by another buyer, or released. */
	GONE

}
