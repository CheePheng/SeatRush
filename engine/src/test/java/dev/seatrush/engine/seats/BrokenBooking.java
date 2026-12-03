package dev.seatrush.engine.seats;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The deliberately broken booking path of ARCHITECTURE.md 6.5, for the checker-must-fail test
 * only: a hold without the state check, and a sale without the {@code hold_id} check, run against
 * a test-only copy of the schema without {@code tickets_one_per_seat}. It never runs in the engine.
 */
final class BrokenBooking implements Crowd.Booking {

	/** {@link SeatService#HOLD} without its state check: it takes the seat whatever its state. */
	static final String HOLD_WITHOUT_STATE_CHECK = """
			UPDATE seats
			   SET status = 'HELD', hold_id = :holdId, held_by = :buyerId,
			       held_until_ms = :now + :holdMs, hold_extensions = 0
			 WHERE show_id = :showId AND seat_id = :seatId""";

	/** {@link SeatService#SELL} without its {@code hold_id} and state checks. */
	static final String SELL_WITHOUT_HOLD_CHECK = """
			UPDATE seats SET status = 'SOLD', sold_to = :buyerId
			 WHERE show_id = :showId AND seat_id = :seatId""";

	private final JdbcClient jdbc;

	private final TransactionTemplate transactions;

	BrokenBooking(JdbcClient jdbc, TransactionTemplate transactions) {
		this.jdbc = jdbc;
		this.transactions = transactions;
	}

	@Override
	public HoldOutcome hold(ShowSeats show, UUID buyerId, int seatId, boolean fallback) {
		long now = show.clock().nowMs();
		UUID holdId = UUID.randomUUID();
		try {
			this.jdbc.sql(HOLD_WITHOUT_STATE_CHECK)
				.param("holdId", holdId)
				.param("buyerId", buyerId)
				.param("now", now)
				.param("holdMs", show.settings().holdMs())
				.param("showId", show.showId())
				.param("seatId", seatId)
				.update();
		}
		catch (DuplicateKeyException ex) {
			return new HoldOutcome.AlreadyHolding();
		}
		return new HoldOutcome.Held(holdId, seatId, now + show.settings().holdMs(), 0, false);
	}

	/** The broken path does not extend holds. */
	@Override
	public ExtendOutcome extend(ShowSeats show, UUID buyerId, UUID holdId) {
		return new ExtendOutcome.HoldExpired();
	}

	@Override
	public ReleaseOutcome release(ShowSeats show, UUID buyerId, UUID holdId) {
		Optional<Integer> seat = this.jdbc.sql(SeatService.RELEASE)
			.param("showId", show.showId())
			.param("holdId", holdId)
			.param("buyerId", buyerId)
			.query(Integer.class)
			.optional();
		return seat.<ReleaseOutcome>map(ReleaseOutcome.Released::new).orElseGet(ReleaseOutcome.HoldExpired::new);
	}

	@Override
	public Sale sell(ShowSeats show, UUID holdId, int seatId, UUID buyerId, UUID paymentId) {
		long now = show.clock().nowMs();
		String ticketId = SeatService.ticketCode(show.hall(), seatId);
		return Objects.requireNonNull(this.transactions.execute((status) -> {
			this.jdbc.sql(SELL_WITHOUT_HOLD_CHECK)
				.param("buyerId", buyerId)
				.param("showId", show.showId())
				.param("seatId", seatId)
				.update();
			this.jdbc.sql(SeatService.ISSUE_TICKET)
				.param("showId", show.showId())
				.param("seatId", seatId)
				.param("ticketId", ticketId)
				.param("buyerId", buyerId)
				.param("paymentId", paymentId)
				.param("issuedAtMs", now)
				.update();
			return new Sale.Sold(new Ticket(ticketId, show.showId(), seatId, buyerId, paymentId, now));
		}));
	}

	/** A stand-in payment in the test-only schema. */
	@Override
	public UUID payment(ShowSeats show, UUID buyerId, UUID holdId, int seatId) {
		return TestShows.standInPayment(this.jdbc, show.showId(), buyerId, holdId, seatId);
	}

}
