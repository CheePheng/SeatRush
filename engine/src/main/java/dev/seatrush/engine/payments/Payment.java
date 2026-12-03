package dev.seatrush.engine.payments;

import java.util.UUID;

import org.jspecify.annotations.Nullable;

/**
 * A payment, as stored in {@code payments} (ARCHITECTURE.md Section 7). Its id is its key at the bank.
 * @param staged whether its first bank call carried the staging header (whatever then happened to
 * that call: a {@code 202} says {@code staged: true} only if the call's read timed out)
 * @param timedOut whether a pay request's bank call for it timed out or failed while it was still
 * open ({@code recoveredFromTimeout}); fixed once it is settled
 * @param settledBy the path that settled it, once it is captured or being refunded
 * @param refundReason why it is refunded, if it is
 * @param createdAtWallMs Unix ms when it was recorded
 * @param nextCheckAt Unix ms when the reconciler may next lease it
 * @param settledAtWallMs Unix ms when it was settled: the ticket's purchase time
 * @param retryFoundCharge once a retry has captured it: whether the retry's bank call found the
 * charge an earlier try had made (the bank answered {@code replayed: true}) or made it, no earlier
 * try having charged the key; null if another path captured it, or it is not captured
 */
public record Payment(UUID id, UUID showId, UUID buyerId, UUID holdId, int seatId, int amountCoins,
		PaymentStatus status, boolean staged, boolean timedOut, @Nullable SettledBy settledBy,
		@Nullable RefundReason refundReason, int attempts, long createdAtWallMs, long nextCheckAt,
		@Nullable Long settledAtWallMs, @Nullable Boolean retryFoundCharge) {
}
