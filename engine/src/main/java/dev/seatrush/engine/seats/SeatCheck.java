package dev.seatrush.engine.seats;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The seat part of the end-of-show check (ARCHITECTURE.md 6.5, 6.6), in SQL: it compares the seat
 * rows with the tickets instead of trusting the code that wrote them. M4 runs it, with the money
 * part of M3, once the show's payments have settled.
 *
 * <p>{@code seatsWithTwoTickets} is for the broken-path test only: with {@code tickets_one_per_seat}
 * in place it is 0 whatever the booking code does, so it is no proof. {@code seatLedgerMismatches}
 * can be non-zero with every constraint in place.
 */
@Component
public class SeatCheck {

	static final String SEAT_LEDGER = """
			SELECT (SELECT count(*) FROM tickets WHERE show_id = :showId) AS sold,
			       (SELECT count(*) FROM seats s
			         WHERE s.show_id = :showId AND s.status = 'SOLD'
			           AND NOT EXISTS (SELECT 1 FROM tickets t
			                            WHERE t.show_id = s.show_id AND t.seat_id = s.seat_id))
			           AS sold_without_ticket,
			       (SELECT count(*) FROM tickets t
			         WHERE t.show_id = :showId
			           AND NOT EXISTS (SELECT 1 FROM seats s
			                            WHERE s.show_id = t.show_id AND s.seat_id = t.seat_id
			                              AND s.status = 'SOLD' AND s.sold_to = t.buyer_id))
			           AS tickets_without_their_sale,
			       (SELECT count(*) FROM (SELECT seat_id FROM tickets WHERE show_id = :showId
			                               GROUP BY seat_id HAVING count(*) > 1) AS twice)
			           AS seats_with_two_tickets""";

	private static final Logger logger = LoggerFactory.getLogger(SeatCheck.class);

	private final JdbcClient jdbc;

	public SeatCheck(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Checks a show, with its own count of tickets refused by layer 2. */
	public SeatCheckResult check(ShowSeats show) {
		return check(show.showId(), show.secondTicketsRefused());
	}

	/**
	 * Checks the show's seats against its tickets, and logs one line if anything is wrong.
	 * @param secondTicketsRefused what the sale code counted for the show
	 */
	public SeatCheckResult check(UUID showId, long secondTicketsRefused) {
		SeatCheckResult result = this.jdbc.sql(SEAT_LEDGER)
			.param("showId", showId)
			.query((rs, row) -> new SeatCheckResult(rs.getLong("sold"), secondTicketsRefused,
					rs.getLong("sold_without_ticket"), rs.getLong("tickets_without_their_sale"),
					rs.getLong("seats_with_two_tickets")))
			.single();
		if (!result.clean()) {
			logger.warn("Show {}: the seat check found a problem: {}", showId, result);
		}
		return result;
	}

}
