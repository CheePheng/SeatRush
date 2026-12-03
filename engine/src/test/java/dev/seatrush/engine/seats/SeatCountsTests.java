package dev.seatrush.engine.seats;

import java.util.List;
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
 * What the show's conductor reads and does with the seats (M4): the gate's counts, in which a held
 * seat whose hold has run out counts as free, so that a stalled sweeper cannot stall admissions
 * (ARCHITECTURE.md 6.2); the bots' snapshot of free seats, best first (6.5); and, at a show's end,
 * the release of its open holds, all but those whose payment the bank may still charge (6.1).
 */
@WithTestDatabase
@SpringBootTest
class SeatCountsTests {

	@Autowired
	private ShowStore shows;

	@Autowired
	private SeatService seats;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aHoldThatHasRunOutCountsAsFreeBeforeAnySweep() {
		ManualWallClock wall = new ManualWallClock();
		TestShow show = TestShows.create(this.shows, this.seats, new Hall(1, 5), new ShowClock(wall),
				SeatSettings.STANDARD, 3);
		assertThat(this.seats.hold(show.seats(), show.buyer(0), 3, false)).isInstanceOf(HoldOutcome.Held.class);
		UUID sold = held(show, 1, 1);
		assertThat(this.seats.sell(show.seats(), sold, 1, show.buyer(1),
				TestShows.standInPayment(this.jdbc, show.id(), show.buyer(1), sold, 1)))
			.isInstanceOf(Sale.Sold.class);
		long now = show.seats().clock().nowMs();
		assertThat(this.seats.counts(show.seats(), now)).isEqualTo(new SeatCounts(3, 1, 1));
		// Seat 3 is the best (the centre of the row); seat 1 is sold.
		assertThat(this.seats.freeSeats(show.seats(), now)).containsExactly(2, 4, 5);

		// The hold runs out; no sweep has run.
		wall.advanceMs(SeatSettings.STANDARD.holdMs());
		now = show.seats().clock().nowMs();
		assertThat(TestShows.seat(this.jdbc, show.id(), 3).status()).isEqualTo(SeatState.HELD);
		assertThat(this.seats.counts(show.seats(), now)).isEqualTo(new SeatCounts(4, 0, 1));
		assertThat(this.seats.freeSeats(show.seats(), now)).containsExactly(3, 2, 4, 5);
	}

	@Test
	void theEndReleasesTheOpenHoldsButNotThoseWithAPaymentInProgress() {
		ManualWallClock wall = new ManualWallClock();
		TestShow show = TestShows.create(this.shows, this.seats, new Hall(1, 3), new ShowClock(wall),
				SeatSettings.STANDARD, 3);
		held(show, 0, 1);
		UUID paying = held(show, 1, 2);
		held(show, 2, 3);
		// Buyer 1's payment is UNKNOWN: the bank may have charged it, so its seat is left to it.
		this.jdbc.sql("""
				INSERT INTO payments (id, show_id, buyer_id, hold_id, seat_id, amount_coins, status, timed_out,
				                      created_at_wall_ms, next_check_at)
				VALUES (:id, :showId, :buyerId, :holdId, 2, 48, 'UNKNOWN', true, 0, 0)""")
			.param("id", UUID.randomUUID())
			.param("showId", show.id())
			.param("buyerId", show.buyer(1))
			.param("holdId", paying)
			.update();
		// Buyer 2's hold has run out, unswept.
		wall.advanceMs(SeatSettings.STANDARD.holdMs() + 1);
		long cursor = show.seats().changes().cursor();
		List<Integer> released = this.seats.releaseOpenHolds(show.seats(), 5);
		assertThat(released).containsExactly(1, 3);
		assertThat(TestShows.seats(this.jdbc, show.id())).extracting(TestShows.SeatRow::status)
			.containsExactly(SeatState.FREE, SeatState.HELD, SeatState.FREE);
		assertThat(show.seats().changes().since(cursor)).extracting(SeatChanges.Change::seatId).containsExactly(1, 3);
	}

	private UUID held(TestShow show, int buyer, int seat) {
		HoldOutcome outcome = this.seats.hold(show.seats(), show.buyer(buyer), seat, false);
		assertThat(outcome).isInstanceOf(HoldOutcome.Held.class);
		return ((HoldOutcome.Held) outcome).holdId();
	}

}
