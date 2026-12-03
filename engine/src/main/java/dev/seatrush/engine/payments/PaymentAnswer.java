package dev.seatrush.engine.payments;

/**
 * The answer to a pay request, as the API sends it (ARCHITECTURE.md Section 5): the HTTP status and
 * the JSON body. A final answer is stored with its idempotency key and replayed for the same key,
 * with {@code replayed} set (the API adds {@code Idempotency-Replayed: true}).
 */
public record PaymentAnswer(int status, String body, boolean replayed) {
}
