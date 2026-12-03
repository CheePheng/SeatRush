package dev.seatrush.engine.payments;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.ReleaseOutcome;
import dev.seatrush.engine.seats.SeatState;
import dev.seatrush.engine.seats.TestShows;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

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

	private long waitingForALock() {
		return count("""
				SELECT count(*) FROM pg_stat_activity
				 WHERE wait_event_type = 'Lock' AND query LIKE '%seats%' AND query LIKE '%held_by%'""",
				java.util.Map.of());
	}

}
