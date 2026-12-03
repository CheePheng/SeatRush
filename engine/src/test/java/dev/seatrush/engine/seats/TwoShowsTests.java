package dev.seatrush.engine.seats;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import dev.seatrush.engine.seats.TestShows.TestShow;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import dev.seatrush.engine.testdb.WithTestDatabase;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Two shows at once whose clocks differ (ARCHITECTURE.md D10, Section 12): one runs at normal
 * speed, the other fast-forwarded 8 times. Both hold the same seat numbers, so a statement without
 * its show filter would act on the other show's rows at the wrong time. Each show's real sweeper
 * runs on PostgreSQL, on the same wall clock.
 */
@WithTestDatabase
@SpringBootTest
class TwoShowsTests {

	private static final long HOLD_MS = SeatSettings.STANDARD.holdMs();

	@Autowired
	private ShowStore shows;

	@Autowired
	private SeatService seats;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private TransactionTemplate transactions;

	@Test
	void eachSweeperFreesOnlyItsOwnShowsExpiredHoldsAndWritesOnlyToItsOwnStream() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		TestShow normal = show(wall);
		TestShow fast = show(wall);
		fast.seats().clock().setSpeed(ShowClock.FAST_FORWARD_SPEED);
		for (TestShow show : List.of(normal, fast)) {
			for (int seat = 1; seat <= 2; seat++) {
				assertThat(this.seats.hold(show.seats(), show.buyer(seat - 1), seat, false))
					.isInstanceOf(HoldOutcome.Held.class);
			}
		}
		try (SeatSweeper normalSweeper = SeatSweeper.start(this.seats, normal.seats());
				SeatSweeper fastSweeper = SeatSweeper.start(this.seats, fast.seats())) {

			// 20 s of wall time: 20 s in the normal show, 160 s in the fast one. Only the fast
			// show's holds (2:00 each) have run out.
			wall.advanceMs(20_000);
			awaitSweepAt(normalSweeper, 20_000);
			awaitSweepAt(fastSweeper, 160_000);
			assertThat(statuses(fast)).containsExactly(SeatState.FREE, SeatState.FREE, SeatState.FREE);
			assertThat(statuses(normal)).containsExactly(SeatState.HELD, SeatState.HELD, SeatState.FREE);
			assertThat(changes(fast)).containsExactly(tuple(1, SeatState.HELD), tuple(2, SeatState.HELD),
					tuple(1, SeatState.FREE), tuple(2, SeatState.FREE));
			assertThat(changes(normal)).containsExactly(tuple(1, SeatState.HELD), tuple(2, SeatState.HELD));

			// The setup catches a missing show filter: the fast show's sweep without it, rolled
			// back, would have freed the normal show's holds too.
			assertThat(unfilteredSweepWouldFree(normal.id(), fast.seats().clock().nowMs())).isEqualTo(2);

			// The fast show's seat 1 again, in its own time; the normal show's holds stay.
			assertThat(this.seats.hold(fast.seats(), fast.buyer(2), 1, false)).isInstanceOf(HoldOutcome.Held.class);
			assertThat(this.seats.hold(normal.seats(), normal.buyer(2), 1, false))
				.isInstanceOf(HoldOutcome.SeatTaken.class);

			// 100 s more: the normal show reaches 120 s and its holds run out; the fast show reaches
			// 960 s, so its new hold (until 280 s) has run out too.
			wall.advanceMs(100_000);
			awaitSweepAt(normalSweeper, 120_000);
			awaitSweepAt(fastSweeper, 960_000);
			assertThat(statuses(normal)).containsExactly(SeatState.FREE, SeatState.FREE, SeatState.FREE);
			assertThat(statuses(fast)).containsExactly(SeatState.FREE, SeatState.FREE, SeatState.FREE);
			assertThat(changes(normal)).containsExactly(tuple(1, SeatState.HELD), tuple(2, SeatState.HELD),
					tuple(1, SeatState.FREE), tuple(2, SeatState.FREE));
			assertThat(changes(fast)).containsExactly(tuple(1, SeatState.HELD), tuple(2, SeatState.HELD),
					tuple(1, SeatState.FREE), tuple(2, SeatState.FREE), tuple(1, SeatState.HELD),
					tuple(1, SeatState.FREE));
			// Each stream's times are its own show's.
			assertThat(normal.seats().changes().since(2)).extracting(SeatChanges.Change::showTimeMs)
				.allSatisfy((time) -> assertThat(time).isBetween(HOLD_MS, HOLD_MS + 1_000));
			assertThat(fast.seats().changes().since(2).getFirst().showTimeMs()).isBetween(HOLD_MS, 161_000L);
			assertThat(normalSweeper.failures()).isZero();
			assertThat(fastSweeper.failures()).isZero();
		}
	}

	private TestShow show(ManualWallClock wall) {
		return TestShows.create(this.shows, this.seats, new Hall(1, 3), new ShowClock(wall), SeatSettings.STANDARD, 3);
	}

	private List<SeatState> statuses(TestShow show) {
		return TestShows.seats(this.jdbc, show.id()).stream().map(TestShows.SeatRow::status).toList();
	}

	private static List<org.assertj.core.groups.Tuple> changes(TestShow show) {
		return show.seats()
			.changes()
			.since(0)
			.stream()
			.map((change) -> tuple(change.seatId(), change.state()))
			.toList();
	}

	/** How many of the show's seats the sweep statement without its show filter would free. */
	private int unfilteredSweepWouldFree(UUID showId, long now) {
		Integer freed = this.transactions.execute((status) -> {
			List<UUID> shows = this.jdbc.sql("""
					UPDATE seats
					   SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL
					 WHERE status = 'HELD' AND held_until_ms <= :now
					RETURNING show_id""")
				.param("now", now)
				.query(UUID.class)
				.list();
			status.setRollbackOnly();
			return (int) shows.stream().filter(showId::equals).count();
		});
		return (freed != null) ? freed : -1;
	}

	private static void awaitSweepAt(SeatSweeper sweeper, long showTimeMs) throws InterruptedException {
		await(() -> sweeper.lastSweepAtMs() >= showTimeMs);
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Not reached within 10 s");
			}
			Thread.sleep(5);
		}
	}

}
