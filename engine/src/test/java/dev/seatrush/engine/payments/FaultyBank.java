package dev.seatrush.engine.payments;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

import dev.seatrush.engine.web.PretendBankConnector;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;

/**
 * The engine's bank client with faults a test can switch on: a charge that never reaches the bank
 * (the connection dropped before the request), a charge whose answer is lost once the bank has made
 * it (a timeout without the staged 4 s wait, from M4), a charge held back before it is sent (a late
 * charge), a refund whose answer is lost after the bank made it, an action run just before a void
 * is sent, and the reconciler stopped in the middle of a step. The payment test context uses it in
 * place of the plain client; with no fault switched on it is the plain client.
 */
public class FaultyBank extends BankClient {

	/** Where a stopped reconciler stopped: before or after one of its bank calls. */
	public record StopPoint(String call, UUID key, boolean afterTheCall) {
	}

	/** The reconciler stopped, as a crash would stop it: an Error, which nothing in it catches. */
	public static final class ReconcilerStopped extends Error {

		ReconcilerStopped(StopPoint at) {
			super("The reconciler stopped " + (at.afterTheCall() ? "after " : "before ") + at.call() + " for " + at.key());
		}

	}

	private static final ThreadLocal<Boolean> RECONCILING = new ThreadLocal<>();

	private final Set<UUID> dropNextChargeOf = ConcurrentHashMap.newKeySet();

	private final Map<UUID, CountDownLatch> holdChargeOf = new ConcurrentHashMap<>();

	private final Map<UUID, CountDownLatch> chargeHeldOf = new ConcurrentHashMap<>();

	private final Set<UUID> loseNextRefundAnswerOf = ConcurrentHashMap.newKeySet();

	private final Set<UUID> loseNextChargeAnswerOf = ConcurrentHashMap.newKeySet();

	private final AtomicReference<@Nullable Runnable> beforeNextVoid = new AtomicReference<>();

	private final Map<UUID, Runnable> afterNextFindChargeOf = new ConcurrentHashMap<>();

	private volatile @Nullable Predicate<StopPoint> stopReconciler;

	public FaultyBank(PretendBankConnector connector, PaymentSettings settings, JsonMapper jsonMapper) {
		super(connector, settings, jsonMapper);
	}

	/** Switches every fault off. */
	public void reset() {
		this.dropNextChargeOf.clear();
		this.holdChargeOf.values().forEach(CountDownLatch::countDown);
		this.holdChargeOf.clear();
		this.chargeHeldOf.clear();
		this.loseNextRefundAnswerOf.clear();
		this.loseNextChargeAnswerOf.clear();
		this.beforeNextVoid.set(null);
		this.afterNextFindChargeOf.clear();
		this.stopReconciler = null;
	}

	/** The payer's next charge never reaches the bank: the engine sees a connection error. */
	public void dropNextChargeOf(UUID payer) {
		this.dropNextChargeOf.add(payer);
	}

	/**
	 * The payer's next charge reaches the bank, which makes it (or replays it); its answer is lost,
	 * as if the engine's read had timed out. The engine sees a timeout at once, without the staged
	 * answer's real 4 s wait.
	 */
	public void loseNextChargeAnswerOf(UUID payer) {
		this.loseNextChargeAnswerOf.add(payer);
	}

	/**
	 * The payer's next charge waits before it is sent, until {@code release} counts down.
	 * @return a latch that counts down once the charge is waiting
	 */
	public CountDownLatch holdNextChargeOf(UUID payer, CountDownLatch release) {
		CountDownLatch held = new CountDownLatch(1);
		this.chargeHeldOf.put(payer, held);
		this.holdChargeOf.put(payer, release);
		return held;
	}

	/** The next refund of the key reaches the bank, which makes it; its answer is lost. */
	public void loseNextRefundAnswerOf(UUID key) {
		this.loseNextRefundAnswerOf.add(key);
	}

	/** Runs {@code action} just before the next void is sent to the bank. */
	public void beforeNextVoid(Runnable action) {
		this.beforeNextVoid.set(action);
	}

	/** Runs {@code action} once the bank has answered the next status query for the key, before the caller goes on. */
	public void afterNextFindChargeOf(UUID key, Runnable action) {
		this.afterNextFindChargeOf.put(key, action);
	}

	/** Stops the reconciler at the points the predicate picks, on threads run through {@link #asReconciler}. */
	public void stopReconcilerAt(@Nullable Predicate<StopPoint> where) {
		this.stopReconciler = where;
	}

	/** Runs {@code run} as the reconciler: the stop points apply to its bank calls. */
	public static <T> T asReconciler(Supplier<T> run) {
		RECONCILING.set(Boolean.TRUE);
		try {
			return run.get();
		}
		finally {
			RECONCILING.remove();
		}
	}

	@Override
	public BankCharge charge(UUID key, UUID showId, UUID payer, int amountCoins, boolean staged) {
		requireNoTransaction();
		if (this.dropNextChargeOf.remove(payer)) {
			throw new BankUnavailableException("Pretend Bank could not be reached: the connection dropped (a test fault)",
					false, new IOException("Connection reset (a test fault)"));
		}
		CountDownLatch release = this.holdChargeOf.remove(payer);
		if (release != null) {
			CountDownLatch held = this.chargeHeldOf.remove(payer);
			if (held != null) {
				held.countDown();
			}
			await(release);
		}
		BankCharge charge = super.charge(key, showId, payer, amountCoins, staged);
		if (this.loseNextChargeAnswerOf.remove(payer)) {
			throw new BankUnavailableException("Pretend Bank did not answer in time (a test fault: the charge was made)",
					true, new IOException("Read timed out (a test fault)"));
		}
		return charge;
	}

	@Override
	public Optional<BankCharge> findCharge(UUID key) {
		stop("findCharge", key, false);
		Optional<BankCharge> found = super.findCharge(key);
		Runnable after = this.afterNextFindChargeOf.remove(key);
		if (after != null) {
			after.run();
		}
		stop("findCharge", key, true);
		return found;
	}

	@Override
	public BankCharge voidCharge(UUID key) {
		stop("voidCharge", key, false);
		Runnable before = this.beforeNextVoid.getAndSet(null);
		if (before != null) {
			before.run();
		}
		BankCharge result = super.voidCharge(key);
		stop("voidCharge", key, true);
		return result;
	}

	@Override
	public BankRefund refund(UUID key) {
		stop("refund", key, false);
		BankRefund refund = super.refund(key);
		if (this.loseNextRefundAnswerOf.remove(key)) {
			throw new BankUnavailableException("Pretend Bank did not answer in time (a test fault: the refund was made)",
					true, new IOException("Read timed out (a test fault)"));
		}
		stop("refund", key, true);
		return refund;
	}

	private void stop(String call, UUID key, boolean after) {
		Predicate<StopPoint> where = this.stopReconciler;
		if (where != null && Boolean.TRUE.equals(RECONCILING.get())) {
			StopPoint point = new StopPoint(call, key, after);
			if (where.test(point)) {
				throw new ReconcilerStopped(point);
			}
		}
	}

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(Duration.ofSeconds(60).toMillis(), TimeUnit.MILLISECONDS)) {
				throw new IllegalStateException("A held charge was never released");
			}
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
	}

}
