package dev.seatrush.engine.seats;

import java.util.UUID;

/**
 * A ticket, as stored in {@code tickets}.
 * @param id its short code, such as {@code 7Q4-F12}
 * @param issuedAtMs the show time of the sale
 */
public record Ticket(String id, UUID showId, int seatId, UUID buyerId, UUID paymentId, long issuedAtMs) {
}
