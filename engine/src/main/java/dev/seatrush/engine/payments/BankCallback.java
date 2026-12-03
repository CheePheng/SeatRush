package dev.seatrush.engine.payments;

import java.util.UUID;

import org.jspecify.annotations.Nullable;

/**
 * A callback from Pretend Bank, as posted to the engine's callback route: one copy of an event.
 * Both copies of an event carry the same {@code eventId}.
 * @param kind {@code charge.succeeded} or {@code charge.refunded}
 * @param chargeKey the charge's key: the engine's payment id
 * @param refundId the bank's refund, for a refund event
 */
public record BankCallback(@Nullable UUID eventId, @Nullable String kind, @Nullable UUID chargeId,
		@Nullable UUID chargeKey, @Nullable UUID showId, @Nullable String payerRef, @Nullable Integer amountCoins,
		@Nullable UUID refundId) {

	static final String CHARGE = "charge.succeeded";

	static final String REFUND = "charge.refunded";

}
