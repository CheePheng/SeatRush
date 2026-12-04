package dev.seatrush.engine.api;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.jspecify.annotations.Nullable;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** What {@code GET /state} reads from the database besides the show itself: the buyer's ticket. */
@Repository
class ApiReads {

	/** The buyer's ticket, with its payment's capture time (the ticket's {@code boughtAtServerMs}). */
	static final String TICKET_OF_BUYER = """
			SELECT t.id, t.seat_id, t.payment_id, p.settled_at_wall_ms
			  FROM tickets t JOIN payments p ON p.id = t.payment_id
			 WHERE t.show_id = :showId AND t.buyer_id = :buyerId""";

	/** A ticket, as {@code you.ticket} shows it. */
	record TicketRow(String ticketId, int seatId, UUID paymentId, @Nullable Long boughtAtServerMs) {
	}

	private final JdbcClient jdbc;

	ApiReads(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<TicketRow> ticket(UUID showId, UUID buyerId) {
		return this.jdbc.sql(TICKET_OF_BUYER)
			.param("showId", showId)
			.param("buyerId", buyerId)
			.query((rs, row) -> new TicketRow(rs.getString("id"), rs.getInt("seat_id"),
					Objects.requireNonNull(rs.getObject("payment_id", UUID.class)),
					rs.getObject("settled_at_wall_ms", Long.class)))
			.optional();
	}

}
