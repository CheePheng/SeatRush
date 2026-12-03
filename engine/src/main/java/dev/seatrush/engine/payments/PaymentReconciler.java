package dev.seatrush.engine.payments;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import dev.seatrush.engine.jobs.BackgroundLoop;
import dev.seatrush.engine.seats.OpenShows;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The reconciler (ARCHITECTURE.md 6.4): the fourth path that can finish a payment. Every 2 s of wall
 * time it leases up to 20 payments that are open ({@code PENDING}, {@code UNKNOWN}) or owe a refund
 * ({@code REFUND_DUE}) and are due, in one short transaction that commits before any bank call, so
 * no row stays locked while the bank is called and a visitor's retry never waits on it. Then, for
 * each, outside any transaction: it asks the bank about the key and settles a charge, cancels a
 * void, waits for a payment under 30 s old, or voids an older one's key; and it refunds what is
 * owed. Its bank calls retry ({@link ReconcilerBank}); the 30 s lease outlasts them.
 *
 * <p>It serves the shows this engine runs ({@link OpenShows}), which in the engine is every show in
 * the database. Wall-clock times ({@code next_check_at}) come from the injected clock.
 *
 * <p>Like the sweeper it catches whatever one payment's step throws and goes on with the next; only
 * an {@link Error} stops a run, as a crash would, and the payments it had leased come back when
 * their lease runs out. It runs on its own once started ({@code seatrush.jobs.auto-startup}); tests
 * call {@link #reconcileOnce()} themselves.
 */
@Component
public class PaymentReconciler implements SmartLifecycle {

	/**
	 * What one run did with one payment.
	 * @param step {@code settled}, {@code cancelled}, {@code refunded}, {@code refund_due} (the
	 * refund call failed), {@code waiting} (no charge yet, too young to void) or {@code failed}
	 * @param settlement where the payment stands afterwards, if the step got that far
	 */
	public record Reconciled(UUID paymentId, String step, @Nullable Settlement settlement) {
	}

	/**
	 * The lease (6.4): payments that are due, in one short transaction. The subquery is an array, so it
	 * runs once, before the update, whatever plan PostgreSQL picks (as in the sweep, 6.3), and
	 * {@code SKIP LOCKED} leaves payments that another transaction is settling. The statement around
	 * it checks the state again; every row the subquery locked passes. The engine's shows come as one
	 * array (text such as {@code {id,id}}), so their number never meets the driver's limit on
	 * parameters.
	 */
	static final String LEASE = """
			UPDATE payments
			   SET next_check_at = :wallNowMs + :leaseMs, attempts = attempts + 1
			 WHERE id = ANY (ARRAY(SELECT id FROM payments
			                        WHERE status IN ('PENDING', 'UNKNOWN', 'REFUND_DUE')
			                          AND next_check_at <= :wallNowMs
			                          AND show_id = ANY (CAST(:showIds AS uuid[]))
			                        ORDER BY next_check_at LIMIT :batch
			                        FOR UPDATE SKIP LOCKED))
			   AND status IN ('PENDING', 'UNKNOWN', 'REFUND_DUE')
			RETURNING id, status, created_at_wall_ms""";

	private static final Logger logger = LoggerFactory.getLogger(PaymentReconciler.class);

	private final JdbcClient jdbc;

	private final PaymentService payments;

	private final ReconcilerBank bank;

	private final OpenShows openShows;

	private final PaymentSettings settings;

	private final Clock clock;

	private final boolean autoStartup;

	private final BackgroundLoop loop = new BackgroundLoop("The payment reconciler");

	public PaymentReconciler(JdbcClient jdbc, PaymentService payments, ReconcilerBank bank, OpenShows openShows,
			PaymentSettings settings, Clock clock, @Value("${seatrush.jobs.auto-startup:true}") boolean autoStartup) {
		this.jdbc = jdbc;
		this.payments = payments;
		this.bank = bank;
		this.openShows = openShows;
		this.settings = settings;
		this.clock = clock;
		this.autoStartup = autoStartup;
	}

	/** One run: leases the payments that are due, and takes each as far as the bank allows. */
	public List<Reconciled> reconcileOnce() {
		List<UUID> shows = this.openShows.ids();
		if (shows.isEmpty()) {
			return List.of();
		}
		long now = this.clock.millis();
		List<Leased> leased = this.jdbc.sql(LEASE)
			.param("wallNowMs", now)
			.param("leaseMs", this.settings.leaseFor().toMillis())
			.param("showIds", shows.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}")))
			.param("batch", this.settings.leaseBatch())
			.query((rs, row) -> new Leased(Objects.requireNonNull(rs.getObject("id", UUID.class)),
					PaymentStatus.valueOf(rs.getString("status")), rs.getLong("created_at_wall_ms")))
			.list();
		List<Reconciled> done = new ArrayList<>(leased.size());
		for (Leased payment : leased) {
			try {
				done.add(reconcile(payment));
			}
			catch (RuntimeException ex) {
				logger.warn("Payment {}: the reconciler could not finish it this time; it comes back when its lease runs out",
						payment.id(), ex);
				done.add(new Reconciled(payment.id(), "failed", null));
			}
		}
		return done;
	}

	private Reconciled reconcile(Leased leased) {
		if (leased.status() == PaymentStatus.REFUND_DUE) {
			Payment payment = this.payments.find(leased.id()).orElseThrow();
			return refund(this.payments.outcome(payment));
		}
		Optional<BankCharge> charge = this.bank.findCharge(leased.id());
		if (charge.isEmpty()) {
			if (this.clock.millis() - leased.createdAtWallMs() < this.settings.voidAfter().toMillis()) {
				// Under 30 s old: the charge may still be on its way. The lease brings it back.
				return new Reconciled(leased.id(), "waiting", null);
			}
			// The bank never saw it: void the key. A charge that got there first is the answer.
			charge = Optional.of(this.bank.voidCharge(leased.id()));
		}
		BankCharge found = charge.get();
		if (found.isVoid()) {
			return new Reconciled(leased.id(), "cancelled", this.payments.cancel(leased.id()));
		}
		Settlement settled = this.payments.settle(leased.id(), found, SettledBy.RECONCILER);
		if (settled instanceof Settlement.RefundDue) {
			return refund(settled);
		}
		return new Reconciled(leased.id(), "settled", settled);
	}

	private Reconciled refund(Settlement owed) {
		if (!(owed instanceof Settlement.RefundDue due)) {
			return new Reconciled(owed.payment().id(), "settled", owed);
		}
		Settlement after = this.payments.refundNow(due.payment(), this.bank::refund);
		return new Reconciled(owed.payment().id(), (after instanceof Settlement.Refunded) ? "refunded" : "refund_due",
				after);
	}

	private record Leased(UUID id, PaymentStatus status, long createdAtWallMs) {
	}

	/** Runs that finished since the reconciler started on its own. */
	public long runs() {
		return this.loop.runs();
	}

	@Override
	public boolean isAutoStartup() {
		return this.autoStartup;
	}

	@Override
	public void start() {
		this.loop.start("payment-reconciler", this.settings.reconcileEvery(), this::reconcileOnce);
	}

	@Override
	public void stop() {
		this.loop.stop();
	}

	@Override
	public boolean isRunning() {
		return this.loop.isRunning();
	}

}
