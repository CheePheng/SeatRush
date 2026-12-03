package dev.seatrush.engine.payments;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.ReleaseOutcome;
import dev.seatrush.engine.seats.SeatState;
import dev.seatrush.engine.seats.TestShows;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * A release is refused while its hold has a payment {@code PENDING} or {@code UNKNOWN}
 * (ARCHITECTURE.md 6.3), so a charge the bank may already have taken can still buy the seat.
 */
class ReleaseWhilePayingTests extends PaymentTestSupport {

	@Test
	void aReleaseIsRefusedWhileThePaymentIsUnknown() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		String key = key();
		assertThat(pay(scene, 0, key, held, true).status()).isEqualTo(202);
		assertThat(this.seats.release(scene.seats(), scene.buyer(0), held.holdId()))
			.isInstanceOf(ReleaseOutcome.PaymentInProgress.class);
		assertThat(TestShows.seat(this.jdbc, scene.id(), 2).status()).isEqualTo(SeatState.HELD);
		assertThat(pay(scene, 0, key, held, false).status()).isEqualTo(201);
		// Sold: nothing to release.
		assertThat(this.seats.release(scene.seats(), scene.buyer(0), held.holdId()))
			.isInstanceOf(ReleaseOutcome.HoldExpired.class);
	}

	/**
	 * The race the release's order of steps closes: a payment is recorded while the release waits for
	 * the seat's lock (the pay path holds that lock while it inserts the payment). The release then
	 * reads the payments in a statement of its own, so it sees the new payment and refuses. Looked for
	 * inside the release's own update, the payment would be read from a snapshot taken before the
	 * wait, and missed.
	 */
	@Test
	void aReleaseThatWaitedForAPaymentBeingRecordedSeesItAndRefuses() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		CountDownLatch recorded = new CountDownLatch(1);
		CountDownLatch commit = new CountDownLatch(1);
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		UUID paymentId = UUID.randomUUID();
		// The pay path's first transaction, held open: the seat locked, the payment inserted.
		CompletableFuture<Void> paying = CompletableFuture.runAsync(() -> this.transactions.executeWithoutResult((status) -> {
			this.jdbc.sql(PaymentService.LOCK_HOLD)
				.param("showId", scene.id())
				.param("holdId", held.holdId())
				.param("buyerId", scene.buyer(0))
				.param("now", scene.seats().clock().nowMs())
				.query(Integer.class)
				.single();
			this.jdbc.sql(PaymentService.INSERT)
				.param("id", paymentId)
				.param("showId", scene.id())
				.param("buyerId", scene.buyer(0))
				.param("holdId", held.holdId())
				.param("seatId", 2)
				.param("amountCoins", PRICE)
				.param("staged", false)
				.param("nowWallMs", this.clock.millis())
				.param("nextCheckAt", this.clock.millis() + 20_000)
				.update();
			recorded.countDown();
			try {
				commit.await(30, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}), executor);
		assertThat(recorded.await(10, TimeUnit.SECONDS)).isTrue();
		CompletableFuture<ReleaseOutcome> releasing = CompletableFuture
			.supplyAsync(() -> this.seats.release(scene.seats(), scene.buyer(0), held.holdId()), executor);
		// The release waits for the seat's lock.
		until(Duration.ofSeconds(10), () -> waitingForALock() > 0);
		assertThat(releasing).isNotDone();
		commit.countDown();
		paying.get(10, TimeUnit.SECONDS);
		ReleaseOutcome outcome = releasing.get(10, TimeUnit.SECONDS);
		System.out.println("payments: a release that waited for a payment being recorded: " + outcome);
		assertThat(outcome).isInstanceOf(ReleaseOutcome.PaymentInProgress.class);
		assertThat(TestShows.seat(this.jdbc, scene.id(), 2).status()).isEqualTo(SeatState.HELD);
	}

	/**
	 * The other half of that race, through the real pay request (from M3's review): the pay request
	 * keeps the hold's seat locked while it records its payment. The test above plays the pay side
	 * with its own transaction, so a pay request that recorded its payment without that lock passed
	 * it. Here another transaction keeps the buyer's row locked, so the payment's insert, whose
	 * foreign key to the buyer must wait for that lock, pauses the pay request after it has locked
	 * the seat. A release started then must wait for the pay request, see its payment and refuse; the
	 * payment is then captured: one charge, one ticket, no refund.
	 */
	@Test
	void aReleaseDuringThePayRequestWaitsForItsPaymentAndRefuses() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		CountDownLatch buyerLocked = new CountDownLatch(1);
		CountDownLatch letGo = new CountDownLatch(1);
		AtomicInteger lockerPid = new AtomicInteger();
		CompletableFuture<Void> locker = CompletableFuture.runAsync(() -> this.transactions.executeWithoutResult((status) -> {
			lockerPid.set(this.jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single());
			this.jdbc.sql("SELECT id FROM buyers WHERE show_id = :showId AND id = :buyerId FOR UPDATE")
				.param("showId", scene.id())
				.param("buyerId", scene.buyer(0))
				.query(UUID.class)
				.single();
			buyerLocked.countDown();
			try {
				letGo.await(30, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}), executor);
		CompletableFuture<PaymentAnswer> paying;
		CompletableFuture<ReleaseOutcome> releasing;
		try {
			assertThat(buyerLocked.await(10, TimeUnit.SECONDS)).isTrue();
			paying = CompletableFuture.supplyAsync(() -> pay(scene, 0, key(), held, false), executor);
			// The pay request has locked the seat, and its payment's insert waits for the buyer's row.
			int payPid = within(Duration.ofSeconds(10), () -> blockedBy(lockerPid.get(), "INSERT INTO payments%"));
			releasing = CompletableFuture.supplyAsync(() -> this.seats.release(scene.seats(), scene.buyer(0), held.holdId()),
					executor);
			// The release must wait for the pay request's lock on the seat; without it, it ends at once.
			until(Duration.ofSeconds(10),
					() -> releasing.isDone() || blockedBy(payPid, "%FROM seats%FOR NO KEY UPDATE%") != null);
			if (releasing.isDone()) {
				fail("The release did not wait for the pay request recording its payment: " + releasing.join());
			}
		}
		finally {
			letGo.countDown();
		}
		locker.get(10, TimeUnit.SECONDS);
		ReleaseOutcome outcome = releasing.get(10, TimeUnit.SECONDS);
		PaymentAnswer answer = paying.get(15, TimeUnit.SECONDS);
		System.out.println("payments: a release during the pay request: " + outcome + "; the pay request: " + answer);
		assertThat(outcome).isInstanceOf(ReleaseOutcome.PaymentInProgress.class);
		assertThat(answer.status()).isEqualTo(201);
		assertThat(TestShows.seat(this.jdbc, scene.id(), 2).status()).isEqualTo(SeatState.SOLD);
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	private long waitingForALock() {
		return count("""
				SELECT count(*) FROM pg_stat_activity
				 WHERE wait_event_type = 'Lock' AND query LIKE '%seats%' AND query LIKE '%held_by%'""",
				java.util.Map.of());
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

}
