package dev.seatrush.engine.seats;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.seatrush.engine.show.BuyerKind;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import org.jspecify.annotations.Nullable;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Sets up shows for the seat and payment tests, and reads their rows back. */
public final class TestShows {

	/** A show set up for a test: its seats in memory, and its buyers, in the order they were made. */
	public record TestShow(ShowSeats seats, List<UUID> buyers) {

		public UUID id() {
			return this.seats.showId();
		}

		public UUID buyer(int index) {
			return this.buyers.get(index);
		}

	}

	/** A seat row as stored. */
	public record SeatRow(int seatId, SeatState status, @Nullable UUID holdId, @Nullable UUID heldBy,
			@Nullable Long heldUntilMs, int holdExtensions, @Nullable UUID soldTo) {
	}

	/** A ticket row as stored. */
	public record TicketRow(int seatId, String id, UUID buyerId, UUID paymentId, long issuedAtMs) {
	}

	static final String STAND_IN_PAYMENT = """
			INSERT INTO payments (id, show_id, buyer_id, hold_id, seat_id, amount_coins, status, created_at_wall_ms,
			                      next_check_at)
			VALUES (:id, :showId, :buyerId, :holdId, :seatId, 48, 'CANCELLED', 0, 0)""";

	private TestShows() {
	}

	/** Inserts a show, its seats (all free) and {@code buyers} bots, and returns them. */
	public static TestShow create(ShowStore shows, SeatService seats, Hall hall, ShowClock clock, SeatSettings settings,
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

	/**
	 * A stand-in payment for a sale in the seat tests, which take no payments: since V3 a ticket
	 * refers to its payment (for its show, buyer and seat). It is {@code CANCELLED}, so it never
	 * counts as the hold's live payment, never stops a release, and the reconciler never takes it.
	 * @return its id, to sell with
	 */
	public static UUID standInPayment(JdbcClient jdbc, UUID showId, UUID buyerId, @Nullable UUID holdId, int seatId) {
		UUID id = UUID.randomUUID();
		standInPayment(jdbc, id, showId, buyerId, holdId, seatId);
		return id;
	}

	/** {@link #standInPayment(JdbcClient, UUID, UUID, UUID, int)} with a given id. */
	public static void standInPayment(JdbcClient jdbc, UUID paymentId, UUID showId, UUID buyerId, @Nullable UUID holdId,
			int seatId) {
		jdbc.sql(STAND_IN_PAYMENT)
			.param("id", paymentId)
			.param("showId", showId)
			.param("buyerId", buyerId)
			.param("holdId", (holdId != null) ? holdId : UUID.randomUUID())
			.param("seatId", seatId)
			.update();
	}

	public static List<SeatRow> seats(JdbcClient jdbc, UUID showId) {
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

	public static SeatRow seat(JdbcClient jdbc, UUID showId, int seatId) {
		return seats(jdbc, showId).get(seatId - 1);
	}

	public static List<TicketRow> tickets(JdbcClient jdbc, UUID showId) {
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
