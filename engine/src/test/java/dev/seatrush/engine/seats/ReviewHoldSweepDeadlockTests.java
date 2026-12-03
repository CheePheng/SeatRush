package dev.seatrush.engine.seats;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.seatrush.engine.show.BuyerKind;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import dev.seatrush.engine.testdb.WithTestDatabase;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of M2. ARCHITECTURE.md 6.3 says that, since the buyer's own expired hold is freed first in a
 * transaction of its own, "a hold waits for at most one row lock and keeps none while it waits". It
 * can still wait while it keeps one.
 *
 * <p>Buyer A holds seat 1 until 150 s of show time. At 140 s A asks for seat 3, whose hold (buyer
 * B's) ran out at 120 s. A's own hold has time left at 140 s, so the hold does not free it first. The
 * sweep reads the clock at 150 s, so it frees seat 1, then seat 2 (buyer C's, run out), then seat 3.
 * A's update of seat 3 takes that seat's row lock, then waits in {@code seats_one_hold_per_buyer} for
 * the sweep that is freeing A's seat 1. When the sweep reaches seat 3, each waits for the other, and
 * PostgreSQL aborts one of them (SQLSTATE 40P01). If it is the hold, {@code hold()} throws instead of
 * answering {@code AlreadyHolding} or {@code Held}.
 *
 * <p>How the interleaving is made: A's {@link SeatService} has a pool of one connection, borrowed by
 * the test, so A reads the clock at 140 s and then waits for that connection; another transaction
 * keeps seat 2 locked, so the sweep stops between seat 1 and seat 3. Seat ids, ranks, holders' ids and
 * the rows' places on disk all run 1, 2, 3, so the sweep meets the seats in that order whatever plan
 * PostgreSQL chooses (seats 2 and 3 are held with {@link SeatService#HOLD} at show time 0 after A's
 * hold, which writes the same rows as holds made at 0 before A's, but after it on disk).
 */
@WithTestDatabase
@SpringBootTest
class ReviewHoldSweepDeadlockTests {

	/** Three rows of one seat: seat ids and ranks agree (1, 2, 3). */
	private static final Hall HALL = new Hall(3, 1);

	@Autowired
	private DataSource dataSource;

	@Autowired
	private ShowStore shows;

	@Autowired
	private SeatService seats;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private TransactionTemplate transactions;

	@Test
	void aHoldThatMeetsTheSweepFreeingTheBuyersOwnHoldAnswersInsteadOfDeadlocking() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		UUID showId = UUID.randomUUID();
		this.shows.insertShow(showId, 1, 1, 3_000);
		List<UUID> ordered = inDatabaseOrder(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
		UUID a = ordered.get(0);
		UUID c = ordered.get(1);
		UUID b = ordered.get(2);
		this.shows.insertBuyers(showId, BuyerKind.BOT, 0, List.of(a, b, c));
		ShowSeats show = this.seats.open(showId, HALL, new ShowClock(wall), SeatSettings.STANDARD);
		assertThat(HALL.bestRanks()).containsExactly(0, 1, 2, 3);

		wall.advanceMs(30_000);
		HoldOutcome.Held own = (HoldOutcome.Held) this.seats.hold(show, a, 1, false);
		assertThat(own.heldUntilMs()).isEqualTo(150_000);
		holdAtShowTimeZero(showId, c, 2);
		holdAtShowTimeZero(showId, b, 3);
		wall.advanceMs(110_000);
		System.out.println("review: the sweep's plan: " + sweepPlan(showId, 150_000));

		HikariDataSource main = this.dataSource.unwrap(HikariDataSource.class);
		HikariConfig config = new HikariConfig();
		config.setJdbcUrl(main.getJdbcUrl());
		config.setUsername(main.getUsername());
		config.setPassword(main.getPassword());
		config.setMaximumPoolSize(1);
		config.setPoolName("review-buyer-a");
		CountDownLatch seatTwoLocked = new CountDownLatch(1);
		CountDownLatch releaseSeatTwo = new CountDownLatch(1);
		CompletableFuture<HoldOutcome> hold = null;
		CompletableFuture<List<Integer>> sweep = null;
		CompletableFuture<Void> locker = null;
		try (HikariDataSource poolA = new HikariDataSource(config)) {
			SeatService seatsA = new SeatService(JdbcClient.create(poolA),
					new TransactionTemplate(new JdbcTransactionManager(poolA)));

			// Another transaction keeps seat 2 locked, so the sweep stops after seat 1.
			locker = CompletableFuture.runAsync(() -> this.transactions.executeWithoutResult((status) -> {
				this.jdbc.sql("SELECT seat_id FROM seats WHERE show_id = :showId AND seat_id = 2 FOR UPDATE")
					.param("showId", showId)
					.query(Integer.class)
					.single();
				seatTwoLocked.countDown();
				await(releaseSeatTwo);
			}), Thread::startVirtualThread);
			assertThat(seatTwoLocked.await(30, TimeUnit.SECONDS)).isTrue();

			// A reads the clock at 140 s, then waits for its only connection.
			Connection borrowed = poolA.getConnection();
			hold = CompletableFuture.supplyAsync(() -> seatsA.hold(show, a, 3, false), Thread::startVirtualThread);
			awaitCondition("A's hold waiting for a connection",
					() -> poolA.getHikariPoolMXBean().getThreadsAwaitingConnection() == 1);

			// The sweep reads the clock at 150 s: it frees seat 1 (A's), then waits for seat 2.
			wall.advanceMs(10_000);
			sweep = CompletableFuture.supplyAsync(() -> this.seats.sweep(show), Thread::startVirtualThread);
			// (A sweep that skips locked rows does not wait; then it is done.)
			CompletableFuture<List<Integer>> sweeping = sweep;
			awaitCondition("the sweep waiting for seat 2's lock", () -> updatesWaitingForALock() == 1 || sweeping.isDone());

			// A's hold goes on: it locks seat 3, then waits for the sweep (one-hold-per-buyer index).
			borrowed.close();
			CompletableFuture<HoldOutcome> holding = hold;
			awaitCondition("A's hold waiting for the sweep", () -> updatesWaitingForALock() == 2 || holding.isDone());

			// The sweep goes on to seat 3, which A's hold has locked.
			releaseSeatTwo.countDown();
			Throwable holdFailure = failure(hold);
			Throwable sweepFailure = failure(sweep);
			System.out.println("review: hold -> " + ((holdFailure != null)
					? "threw " + holdFailure.getClass().getSimpleName() + ", SQLSTATE " + sqlState(holdFailure)
					: hold.get()) + "; sweep -> " + ((sweepFailure != null)
							? "threw " + sweepFailure.getClass().getSimpleName() + ", SQLSTATE " + sqlState(sweepFailure)
							: "freed " + sweep.get()));
			assertThat(holdFailure).as("hold() threw instead of answering (SQLSTATE %s): %s", sqlState(holdFailure),
					holdFailure)
				.isNull();
			assertThat(sweepFailure).as("the sweep threw (SQLSTATE %s): %s", sqlState(sweepFailure), sweepFailure)
				.isNull();
		}
		finally {
			releaseSeatTwo.countDown();
			for (CompletableFuture<?> future : new CompletableFuture<?>[] { hold, sweep, locker }) {
				if (future != null) {
					failure(future);
				}
			}
		}
	}

	/** The three ids in PostgreSQL's uuid order. */
	private List<UUID> inDatabaseOrder(UUID first, UUID second, UUID third) {
		return this.jdbc.sql("SELECT id FROM (VALUES (:first), (:second), (:third)) AS ids (id) ORDER BY id")
			.param("first", first)
			.param("second", second)
			.param("third", third)
			.query(UUID.class)
			.list();
	}

	/** The engine's hold statement, as a request that read the show clock at 0 would run it. */
	private void holdAtShowTimeZero(UUID showId, UUID buyer, int seatId) {
		int held = this.jdbc.sql(SeatService.HOLD)
			.param("holdId", UUID.randomUUID())
			.param("buyerId", buyer)
			.param("now", 0)
			.param("holdMs", SeatSettings.STANDARD.holdMs())
			.param("showId", showId)
			.param("seatId", seatId)
			.update();
		assertThat(held).isEqualTo(1);
	}

	private String sweepPlan(UUID showId, long now) {
		return String.join(" | ", this.jdbc.sql("EXPLAIN " + SeatService.SWEEP)
			.param("showId", showId)
			.param("now", now)
			.query(String.class)
			.list()
			.stream()
			.map(String::strip)
			.toList());
	}

	private long updatesWaitingForALock() {
		return this.jdbc.sql("""
				SELECT count(*) FROM pg_stat_activity
				 WHERE datname = current_database() AND wait_event_type = 'Lock' AND query LIKE 'UPDATE seats%'""")
			.query(Long.class)
			.single();
	}

	private static void awaitCondition(String what, BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Not reached within 30 s: " + what);
			}
			Thread.sleep(5);
		}
	}

	private static void await(CountDownLatch latch) {
		try {
			assertThat(latch.await(60, TimeUnit.SECONDS)).isTrue();
		}
		catch (InterruptedException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static @Nullable Throwable failure(CompletableFuture<?> future) throws InterruptedException {
		try {
			future.get(60, TimeUnit.SECONDS);
			return null;
		}
		catch (ExecutionException ex) {
			return ex.getCause();
		}
		catch (java.util.concurrent.TimeoutException ex) {
			return ex;
		}
	}

	private static @Nullable String sqlState(@Nullable Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof SQLException sql) {
				return sql.getSQLState();
			}
		}
		return null;
	}

}
