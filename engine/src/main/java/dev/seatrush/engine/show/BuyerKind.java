package dev.seatrush.engine.show;

/** Who a buyer is (ARCHITECTURE.md Section 7, {@code buyers.kind}). */
public enum BuyerKind {

	/** The person playing. */
	VISITOR,

	/** A simulated buyer inside the engine (Section 8). */
	BOT,

	/** An HTTP buyer of a load-test crowd show (Section 12, {@code loadtest} profile only). */
	LOAD

}
