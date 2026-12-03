package dev.seatrush.engine.seats;

import java.util.UUID;

import dev.seatrush.engine.seats.TestShows.TestShow;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import dev.seatrush.engine.testdb.WithTestDatabase;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The seat part of the end-of-show check finds each kind of mismatch between seats and tickets
 * (ARCHITECTURE.md 6.5). Each mismatch is written straight into the tables, past the booking code,
 * as a bug in it would.
 */
@WithTestDatabase
@SpringBootTest
class SeatCheckTests {

	@Autowired
	private ShowStore shows;

	@Autowired
	private SeatService seats;

	@Autowired
	private SeatCheck check;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aShowWhoseSeatsMatchItsTicketsIsClean() {
		TestShow show = showWithTwoSales();
		SeatCheckResult result = this.check.check(show.seats());
		assertThat(result).isEqualTo(new SeatCheckResult(2, 0, 0, 0, 0));
		assertThat(result.clean()).isTrue();
	}

	@Test
	void aSeatSoldWithoutATicketIsAMismatch() {
		TestShow show = showWithTwoSales();
		this.jdbc.sql("""
				UPDATE seats SET status = 'SOLD', hold_id = :holdId, held_by = :buyerId, held_until_ms = 0,
				                 sold_to = :buyerId
				 WHERE show_id = :showId AND seat_id = 3""")
			.param("holdId", UUID.randomUUID())
			.param("buyerId", show.buyer(2))
			.param("showId", show.id())
			.update();
		SeatCheckResult result = this.check.check(show.seats());
		assertThat(result.seatsSoldWithoutTicket()).isEqualTo(1);
		assertThat(result.seatLedgerMismatches()).isEqualTo(1);
		assertThat(result.clean()).isFalse();
	}

	@Test
	void aTicketOnASeatThatIsNotSoldIsAMismatch() {
		TestShow show = showWithTwoSales();
		this.jdbc.sql("""
				INSERT INTO tickets (show_id, seat_id, id, buyer_id, payment_id, issued_at_ms)
				VALUES (:showId, 5, 'PLT-A5', :buyerId, :paymentId, 0)""")
			.param("showId", show.id())
			.param("buyerId", show.buyer(2))
			.param("paymentId", TestShows.standInPayment(this.jdbc, show.id(), show.buyer(2), null, 5))
			.update();
		SeatCheckResult result = this.check.check(show.seats());
		assertThat(result.ticketsWithoutTheirSale()).isEqualTo(1);
		assertThat(result.seatLedgerMismatches()).isEqualTo(1);
		assertThat(result.sold()).isEqualTo(3);
	}

	@Test
	void aTicketWhoseSeatIsSoldToAnotherBuyerIsAMismatch() {
		TestShow show = showWithTwoSales();
		// Seat 1 was sold to buyer 0; the seat row now says buyer 2 held and bought it.
		this.jdbc.sql("""
				UPDATE seats SET held_by = :buyerId, sold_to = :buyerId
				 WHERE show_id = :showId AND seat_id = 1""")
			.param("buyerId", show.buyer(2))
			.param("showId", show.id())
			.update();
		SeatCheckResult result = this.check.check(show.seats());
		assertThat(result.ticketsWithoutTheirSale()).isEqualTo(1);
		assertThat(result.seatsSoldWithoutTicket()).isZero();
	}

	@Test
	void eachShowIsCheckedOnItsOwn() {
		TestShow broken = showWithTwoSales();
		TestShow clean = showWithTwoSales();
		this.jdbc.sql("UPDATE seats SET held_by = :buyerId, sold_to = :buyerId WHERE show_id = :showId AND seat_id = 1")
			.param("buyerId", broken.buyer(2))
			.param("showId", broken.id())
			.update();
		assertThat(this.check.check(broken.seats()).clean()).isFalse();
		assertThat(this.check.check(clean.seats()).clean()).isTrue();
	}

	/** Buyers 0 and 1 bought seats 1 and 2; buyer 2 has nothing. */
	private TestShow showWithTwoSales() {
		TestShow show = TestShows.create(this.shows, this.seats, new Hall(1, 6), new ShowClock(new ManualWallClock()),
				SeatSettings.STANDARD, 3);
		for (int buyer = 0; buyer < 2; buyer++) {
			int seatId = buyer + 1;
			HoldOutcome.Held held = (HoldOutcome.Held) this.seats.hold(show.seats(), show.buyer(buyer), seatId, false);
			UUID payment = TestShows.standInPayment(this.jdbc, show.id(), show.buyer(buyer), held.holdId(), seatId);
			assertThat(this.seats.sell(show.seats(), held.holdId(), seatId, show.buyer(buyer), payment))
				.isInstanceOf(Sale.Sold.class);
		}
		return show;
	}

}
