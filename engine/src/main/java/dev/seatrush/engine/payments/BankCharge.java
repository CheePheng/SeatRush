package dev.seatrush.engine.payments;

import java.util.UUID;

import org.jspecify.annotations.Nullable;

/**
 * A charge (or a void) as Pretend Bank answers it. The engine keeps its own copy of the bank's
 * shape: the bank is a separate party, reached over HTTP.
 * @param status {@code charged}, {@code refunded} or {@code voided}
 * @param replayed whether the key already had this row before the request
 * @param voided whether the row is a void tombstone, which refuses any charge with the key
 */
public record BankCharge(UUID chargeId, UUID key, String status, @Nullable UUID showId, @Nullable String payerRef,
		@Nullable Integer amountCoins, boolean replayed, boolean voided) {

	/** Whether the key is a void, which moved no money. */
	public boolean isVoid() {
		return this.voided || "voided".equals(this.status);
	}

	/** Whether money moved and is still with the bank's customer (not refunded). */
	public boolean isCharged() {
		return "charged".equals(this.status);
	}

	/**
	 * This row as a request that found it already there sees it: {@code replayed: true}. The bank's
	 * lookup of a key ({@code GET /bank/charges/{key}}) answers {@code replayed: false}, since it made
	 * nothing; for the engine, a charge found that way was made by an earlier try (M5's review).
	 */
	public BankCharge asFound() {
		return this.replayed ? this
				: new BankCharge(this.chargeId, this.key, this.status, this.showId, this.payerRef, this.amountCoins, true,
						this.voided);
	}

}
