package dev.seatrush.engine.payments;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.TestShows;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * From the third review of M3. D36 and 6.4, step 1: {@code settle()} locks the payment row first,
 * so "a second settle of the same payment waits here, then reads the newest row". No M3 test fails
 * without that lock: on a copy whose {@code settleLocked} reads the payment with a plain
 * {@code SELECT} (no {@code FOR UPDATE}), all 55 of M3's payment tests passed (with this review's
 * other 4), the "retry and reconciler at the same moment" test included (its two settles never
 * overlapped inside their transactions). The
 * conditional state moves still keep the money right on that copy; the slower path throws ("did not
 * move as its lock promised") instead of answering with the outcome.
 *
 * <p>Here the first settle is paused inside its transaction, after it has locked the payment and
 * before it sells the seat: another transaction keeps the seat's row locked, so the sale waits. A
 * second settle of the same payment must then wait for the first's lock on the payment, not go on
 * to the seat; once the seat is let go, both name the same ticket.
 */
class ReviewSettleLockTests extends PaymentTestSupport {

	/** The LOCK statement of settle(), as pg_stat_activity shows it. */
	private static final String LOCK_PATTERN = "SELECT%FROM payments WHERE id = $1 FOR UPDATE";

	/** The sale of settle(), as pg_stat_activity shows it. */
	private static final String SELL_PATTERN = "UPDATE seats SET status = 'SOLD'%";

	@Test
	void aSecondSettleOfThePaymentWaitsForTheFirstsLockOnThePayment() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		// An open payment that the bank has charged: the first call never reached the bank, then the
		// charge was made (as a retry's call would make it).
		this.bank.dropNextChargeOf(scene.buyer(0));
		PaymentAnswer first = pay(scene, 0, key(), held, false);
		assertThat(first.status()).isEqualTo(202);
		UUID paymentId = UUID.fromString((String) body(first).get("paymentId"));
		BankCharge charge = this.bank.charge(paymentId, scene.id(), scene.buyer(0), PRICE, false);
		assertThat(charge.isCharged()).isTrue();

		var executor = Executors.newVirtualThreadPerTaskExecutor();
		CountDownLatch seatLocked = new CountDownLatch(1);
		CountDownLatch letGo = new CountDownLatch(1);
		AtomicInteger lockerPid = new AtomicInteger();
		CompletableFuture<Void> locker = CompletableFuture.runAsync(() -> this.transactions.executeWithoutResult((status) -> {
			lockerPid.set(this.jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single());
			this.jdbc.sql("SELECT seat_id FROM seats WHERE show_id = :showId AND seat_id = 2 FOR NO KEY UPDATE")
				.param("showId", scene.id())
				.query(Integer.class)
				.single();
			seatLocked.countDown();
			try {
				letGo.await(30, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}), executor);

		CompletableFuture<Settlement> firstSettle;
		CompletableFuture<Settlement> secondSettle;
		String secondWaitedFor;
		try {
			assertThat(seatLocked.await(10, TimeUnit.SECONDS)).isTrue();
			firstSettle = CompletableFuture.supplyAsync(() -> this.payments.settle(paymentId, charge, SettledBy.CALLBACK),
					executor);
			// The first settle has locked the payment, and its sale waits for the seat.
			int firstPid = within(Duration.ofSeconds(10), () -> blockedBy(lockerPid.get(), SELL_PATTERN));
			secondSettle = CompletableFuture.supplyAsync(() -> this.payments.settle(paymentId, charge, SettledBy.RECONCILER),
					executor);
			secondWaitedFor = within(Duration.ofSeconds(10), () -> {
				if (blockedBy(firstPid, LOCK_PATTERN) != null) {
					return "the first settle's lock on the payment";
				}
				// Both settles' sales waiting for the seat: the second read the payment as open while
				// the first had it, and went on.
				if (waitingForALock(SELL_PATTERN) > 1) {
					return "the seat, past the payment: it read the payment as open while the first settle had it";
				}
				return secondSettle.isDone() ? "nothing" : null;
			});
		}
		finally {
			letGo.countDown();
		}
		locker.get(10, TimeUnit.SECONDS);
		Object firstOutcome = outcome(firstSettle);
		Object secondOutcome = outcome(secondSettle);
		System.out.println("review: a second settle of the same payment waited for " + secondWaitedFor + "; first: "
				+ firstOutcome + "; second: " + secondOutcome);

		assertThat(secondWaitedFor).isEqualTo("the first settle's lock on the payment");
		assertThat(firstOutcome).isInstanceOf(Settlement.Captured.class);
		assertThat(secondOutcome).as("the second settle returns the outcome, it does not fail")
			.isInstanceOf(Settlement.Captured.class);
		Settlement.Captured captured = (Settlement.Captured) firstOutcome;
		assertThat(((Settlement.Captured) secondOutcome).ticket().id()).isEqualTo(captured.ticket().id());
		assertThat(((Settlement.Captured) secondOutcome).payment().settledBy()).isEqualTo(SettledBy.CALLBACK);
		assertThat(TestShows.tickets(this.jdbc, scene.id())).hasSize(1);
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	/** The settle's result, or the exception it ended with. */
	private static Object outcome(CompletableFuture<Settlement> settle) throws Exception {
		try {
			return settle.get(15, TimeUnit.SECONDS);
		}
		catch (ExecutionException ex) {
			return ex.getCause();
		}
	}

	/** A session that waits for a lock the session {@code pid} holds, running a statement like {@code pattern}. */
	private @Nullable Integer blockedBy(int pid, String pattern) {
		return this.jdbc.sql("""
				SELECT pid FROM pg_stat_activity WHERE :pid = ANY (pg_blocking_pids(pid)) AND query LIKE :pattern
				 ORDER BY pid LIMIT 1""")
			.param("pid", pid)
			.param("pattern", pattern)
			.query(Integer.class)
			.optional()
			.orElse(null);
	}

	/** Sessions waiting for a lock while they run a statement like {@code pattern}. */
	private long waitingForALock(String pattern) {
		return count("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE :pattern",
				java.util.Map.of("pattern", pattern));
	}

}
