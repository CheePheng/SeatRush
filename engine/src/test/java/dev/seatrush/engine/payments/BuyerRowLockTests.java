package dev.seatrush.engine.payments;

import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import org.springframework.dao.DataAccessException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * What a request that keeps a seat's lock can wait for on its buyer's row (ARCHITECTURE.md 6.3; from
 * M3's second review, a rule for M4). A hold, the pay request and the sale write rows whose foreign
 * key refers to {@code buyers (show_id, id)}: the seat's {@code held_by}, the payment's and the
 * ticket's {@code buyer_id}. Each such check takes {@code FOR KEY SHARE} on the buyer's row once the
 * row it writes is locked, and waits for a transaction that holds {@code FOR UPDATE} on the buyer's
 * row. PostgreSQL takes that lock for an update that changes a column of a full unique constraint,
 * such as {@code admission_seq} ({@code buyers_one_admission}) or {@code place}
 * ({@code buyers_one_place}), which M4's admissions write; an update of other columns takes
 * {@code FOR NO KEY UPDATE}, which such a check does not wait for. So an admission transaction must
 * never wait for a seat's lock: the hold it waited for could be waiting for it.
 */
class BuyerRowLockTests extends PaymentTestSupport {

	/** PostgreSQL's SQLSTATE for a lock that {@code NOWAIT} could not take. */
	private static final String LOCK_NOT_AVAILABLE = "55P03";

	@Test
	void anUpdateOfTheBuyersAdmissionMakesTheirHoldWaitWithTheSeatLocked() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		CountDownLatch updated = new CountDownLatch(1);
		CountDownLatch letGo = new CountDownLatch(1);
		AtomicInteger updaterPid = new AtomicInteger();
		CompletableFuture<Void> admitting = CompletableFuture.runAsync(() -> this.transactions.executeWithoutResult((status) -> {
			updaterPid.set(this.jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single());
			this.jdbc.sql("UPDATE buyers SET admission_seq = 1 WHERE show_id = :showId AND id = :buyerId")
				.param("showId", scene.id())
				.param("buyerId", scene.buyer(0))
				.update();
			updated.countDown();
			await(letGo);
		}), executor);
		CompletableFuture<HoldOutcome> holding;
		DataAccessException refused;
		try {
			assertThat(updated.await(10, TimeUnit.SECONDS)).isTrue();
			holding = CompletableFuture.supplyAsync(() -> this.seats.hold(scene.seats(), scene.buyer(0), 2, false),
					executor);
			// The hold has written the seat, and its check of held_by's foreign key waits for the buyer's row.
			within(Duration.ofSeconds(10), () -> blockedBy(updaterPid.get(), "%SET status = 'HELD'%"));
			assertThat(holding).isNotDone();
			// Meanwhile the seat stays locked by the hold.
			refused = catchThrowableOfType(DataAccessException.class,
					() -> this.transactions.executeWithoutResult((status) -> this.jdbc
						.sql("SELECT seat_id FROM seats WHERE show_id = :showId AND seat_id = 2 FOR NO KEY UPDATE NOWAIT")
						.param("showId", scene.id())
						.query(Integer.class)
						.list()));
		}
		finally {
			letGo.countDown();
		}
		admitting.get(10, TimeUnit.SECONDS);
		HoldOutcome outcome = holding.get(10, TimeUnit.SECONDS);
		System.out.println("payments: a hold while its buyer's admission_seq was being updated waited, the seat locked ("
				+ sqlState(refused) + " for another lock on it), then: " + outcome);
		assertThat(sqlState(refused)).as("another transaction's NOWAIT lock on the seat").isEqualTo(LOCK_NOT_AVAILABLE);
		assertThat(outcome).isInstanceOf(HoldOutcome.Held.class);
	}

	@Test
	void anUpdateOfAColumnOutsideTheUniqueConstraintsDoesNotMakeTheHoldWait() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		CountDownLatch updated = new CountDownLatch(1);
		CountDownLatch letGo = new CountDownLatch(1);
		CompletableFuture<Void> updating = CompletableFuture.runAsync(() -> this.transactions.executeWithoutResult((status) -> {
			// A value the outcome CHECK allows (V6, M4); before M4 the column took any text.
			this.jdbc.sql("UPDATE buyers SET outcome = 'stopped' WHERE show_id = :showId AND id = :buyerId")
				.param("showId", scene.id())
				.param("buyerId", scene.buyer(0))
				.update();
			updated.countDown();
			await(letGo);
		}), executor);
		HoldOutcome outcome;
		try {
			assertThat(updated.await(10, TimeUnit.SECONDS)).isTrue();
			// The update's transaction is still open; the hold does not wait for it.
			outcome = CompletableFuture.supplyAsync(() -> this.seats.hold(scene.seats(), scene.buyer(0), 2, false), executor)
				.get(10, TimeUnit.SECONDS);
			assertThat(updating).isNotDone();
		}
		finally {
			letGo.countDown();
		}
		updating.get(10, TimeUnit.SECONDS);
		assertThat(outcome).isInstanceOf(HoldOutcome.Held.class);
	}

	/** A session that waits for a lock the session {@code pid} holds, running a statement like {@code pattern}. */
	private @Nullable Integer blockedBy(int pid, String pattern) {
		return this.jdbc.sql("SELECT pid FROM pg_stat_activity WHERE :pid = ANY (pg_blocking_pids(pid)) AND query LIKE :pattern")
			.param("pid", pid)
			.param("pattern", pattern)
			.query(Integer.class)
			.optional()
			.orElse(null);
	}

	private static @Nullable String sqlState(@Nullable Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof SQLException sql) {
				return sql.getSQLState();
			}
		}
		return null;
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(30, TimeUnit.SECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
