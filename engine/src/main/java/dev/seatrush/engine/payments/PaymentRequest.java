package dev.seatrush.engine.payments;

import java.util.UUID;

/** The body of {@code POST /shows/{showId}/payments} (ARCHITECTURE.md Section 5). */
public record PaymentRequest(UUID holdId, int amountCoins) {
}
