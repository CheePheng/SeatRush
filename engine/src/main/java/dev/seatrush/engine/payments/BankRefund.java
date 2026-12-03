package dev.seatrush.engine.payments;

import java.util.UUID;

/** A refund as Pretend Bank answers it; {@code replayed} if the charge was already refunded. */
public record BankRefund(UUID refundId, UUID chargeId, UUID key, boolean replayed) {
}
