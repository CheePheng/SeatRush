package dev.seatrush.engine.seats;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.seatrush.engine.show.BuyerKind;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import org.jspecify.annotations.Nullable;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Sets up shows for the seat tests, and reads their rows back. */
final class TestShows {

	/** A show set up for a test: its seats in memory, and its buyers, in the order they were made. */
	record TestShow(ShowSeats seats, List<UUID> buyers) {

		UUID id() {
			return this.seats.showId();
		}

		UUID buyer(int index) {
			return this.buyers.get(index);
		}

	}

	/** A seat row as stored. */
	record SeatRow(int seatId, SeatState status, @Nullable UUID holdId, @Nullable UUID heldBy,
			@Nullable Long heldUntilMs, int holdExtensions, @Nullable UUID soldTo) {
	}

	/** A ticket row as stored. */
	record TicketRow(int seatId, String id, UUID buyerId, UUID paymentId, long issuedAtMs) {
	}

	private TestShows() {
	}

	/** Inserts a show, its seats (all free) and {@code buyers} bots, and returns them. */
	static TestShow create(ShowStore shows, SeatService seats, Hall hall, ShowClock clock, SeatSettings settings,
			int buyers) {
		UUID showId = UUID.randomUUID();
		shows.insertShow(showId, 1, 1, 3_000);
		List<UUID> buyerIds = new ArrayList<>(buyers);
		for (int i = 0; i < buyers; i++) {
			buyerIds.add(UUID.randomUUID());
		}
		shows.insertBuyers(showId, BuyerKind.BOT, 0, buyerIds);
		ShowSeats showSeats = seats.open(showId, hall, clock, settings);
		return new TestShow(showSeats, List.copyOf(buyerIds));
	}

	static List<SeatRow> seats(JdbcClient jdbc, UUID showId) {
		return jdbc.sql("""
				SELECT seat_id, status, hold_id, held_by, held_until_ms, hold_extensions, sold_to
				  FROM seats WHERE show_id = :showId ORDER BY seat_id""")
			.param("showId", showId)
			.query((rs, row) -> new SeatRow(rs.getInt("seat_id"), SeatState.valueOf(rs.getString("status")),
					rs.getObject("hold_id", UUID.class), rs.getObject("held_by", UUID.class),
					rs.getObject("held_until_ms", Long.class), rs.getInt("hold_extensions"),
					rs.getObject("sold_to", UUID.class)))
			.list();
	}

	static SeatRow seat(JdbcClient jdbc, UUID showId, int seatId) {
		return seats(jdbc, showId).get(seatId - 1);
	}

	static List<TicketRow> tickets(JdbcClient jdbc, UUID showId) {
		return jdbc.sql("""
				SELECT seat_id, id, buyer_id, payment_id, issued_at_ms
				  FROM tickets WHERE show_id = :showId ORDER BY seat_id, id""")
			.param("showId", showId)
			.query((rs, row) -> new TicketRow(rs.getInt("seat_id"), rs.getString("id"),
					rs.getObject("buyer_id", UUID.class), rs.getObject("payment_id", UUID.class),
					rs.getLong("issued_at_ms")))
			.list();
	}

}
