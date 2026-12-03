package dev.seatrush.engine.bank;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.UUID;

import org.jspecify.annotations.Nullable;

import org.springframework.stereotype.Service;

/**
 * Pretend Bank (ARCHITECTURE.md 6.4): a fake bank inside the engine, with its own schema
 * ({@code bank}) and its own pool ({@link PretendBankDatabase}), reached over HTTP on the loopback
 * port ({@link PretendBankController}). It takes charges by key, refunds them, voids keys as
 * tombstones, answers status queries, and queues two copies of a callback for every charge and
 * refund ({@link PretendBankOutbox}).
 *
 * <p>Its key is whatever the engine sends, the engine's payment id; one key is at most one charge.
 * It never changes a charge to void it: a void is a row of its own, which any later charge with the
 * key meets.
 */
@Service
public class PretendBank {

	/** A charge, a refunded charge, or a void tombstone, as the bank shows it. */
	public record Charge(UUID chargeId, UUID key, String status, @Nullable UUID showId, @Nullable String payerRef,
			@Nullable Integer amountCoins) {

		public boolean isVoid() {
			return VOIDED.equals(this.status);
		}

	}

	/** What the engine asks the bank to charge. */
	public record ChargeRequest(@Nullable UUID key, @Nullable UUID showId, @Nullable String payerRef,
			@Nullable Integer amountCoins) {
	}

	/** The answer to a charge or a void: the row for the key, and whether it was already there. */
	public record ChargeOutcome(Charge charge, boolean replayed) {
	}

	/** A refund, and whether it was already there. */
	public record Refund(UUID refundId, UUID chargeId, UUID key, boolean replayed) {
	}

	/** Why a refund was refused. */
	public enum RefundRefused {

		/** No charge has this key. */
		NO_SUCH_CHARGE,

		/** The key is a void: it never moved money. */
		CHARGE_VOIDED

	}

	/** The same key with a different charge. */
	public static final class KeyReusedException extends RuntimeException {

		KeyReusedException(UUID key) {
			super("Key " + key + " was already used for a different charge");
		}

	}

	static final String CHARGED = "charged";

	static final String REFUNDED = "refunded";

	static final String VOIDED = "voided";

	static final String CHARGE_EVENT = "charge.succeeded";

	static final String REFUND_EVENT = "charge.refunded";

	/** One key, at most one row: the second insert of a key does nothing (6.4). */
	static final String INSERT_CHARGE = """
			INSERT INTO bank.charges (id, key, show_id, payer_ref, amount_coins, status, created_at_wall_ms)
			VALUES (:id, :key, :showId, :payerRef, :amountCoins, 'CHARGED', :nowWallMs)
			ON CONFLICT (key) DO NOTHING""";

	/** A void: a tombstone for the key, unless the key already has a row (a charge, or a void). */
	static final String INSERT_VOID = """
			INSERT INTO bank.charges (id, key, status, created_at_wall_ms)
			VALUES (:id, :key, 'VOIDED', :nowWallMs)
			ON CONFLICT (key) DO NOTHING""";

	static final String FIND_CHARGE = """
			SELECT id, key, status, show_id, payer_ref, amount_coins
			  FROM bank.charges WHERE key = :key""";

	static final String LOCK_CHARGE = FIND_CHARGE + " FOR UPDATE";

	static final String PAYER_CHARGES = """
			SELECT id, key, status, show_id, payer_ref, amount_coins
			  FROM bank.charges WHERE payer_ref = :payerRef AND show_id = :showId
			 ORDER BY created_at_wall_ms, id""";

	/** One refund per charge. */
	static final String INSERT_REFUND = """
			INSERT INTO bank.refunds (id, charge_id, created_at_wall_ms)
			VALUES (:id, :chargeId, :nowWallMs)
			ON CONFLICT (charge_id) DO NOTHING""";

	static final String FIND_REFUND = "SELECT id FROM bank.refunds WHERE charge_id = :chargeId";

	static final String MARK_REFUNDED = "UPDATE bank.charges SET status = 'REFUNDED' WHERE id = :chargeId AND status = 'CHARGED'";

	static final String INSERT_EVENT = """
			INSERT INTO bank.outbox (event_id, charge_id, kind, refund_id, due_at)
			VALUES (:eventId, :chargeId, :kind, :refundId, :dueAt)""";

	/** The charge's own event, to see whether its first copy has gone yet. */
	static final String CHARGE_EVENT_OF = """
			SELECT due_at, copies_sent FROM bank.outbox WHERE charge_id = :chargeId AND kind = 'charge.succeeded'""";

	private final PretendBankDatabase database;

	private final PretendBankSettings settings;

	private final Clock clock;

	public PretendBank(PretendBankDatabase database, PretendBankSettings settings, Clock clock) {
		this.database = database;
		this.settings = settings;
		this.clock = clock;
	}

	/**
	 * Charges the key once: {@code INSERT ... ON CONFLICT (key) DO NOTHING}, and the charge's
	 * callback, in one transaction. If the key already has a row, it is read again (a new statement,
	 * so it sees the committed row) and returned as a replay: the same charge, or the void that came
	 * first, which refuses this charge.
	 * @param late whether the answer will be late (the caller waits before answering); the callback
	 * is then due 10 s after that late answer
	 * @throws KeyReusedException if the key already charged something else
	 */
	public ChargeOutcome charge(UUID key, UUID showId, String payerRef, int amountCoins, boolean late) {
		long now = this.clock.millis();
		UUID chargeId = UUID.randomUUID();
		boolean inserted = this.database.inTransaction(() -> {
			int rows = this.database.jdbc()
				.sql(INSERT_CHARGE)
				.param("id", chargeId)
				.param("key", key)
				.param("showId", showId)
				.param("payerRef", payerRef)
				.param("amountCoins", amountCoins)
				.param("nowWallMs", now)
				.update();
			if (rows == 1) {
				long answeredAt = now + (late ? this.settings.lateAnswer().toMillis() : 0);
				long due = answeredAt
						+ (late ? this.settings.firstCallbackAfterLate() : this.settings.firstCallback()).toMillis();
				insertEvent(chargeId, CHARGE_EVENT, null, due);
			}
			return rows == 1;
		});
		if (inserted) {
			return new ChargeOutcome(new Charge(chargeId, key, CHARGED, showId, payerRef, amountCoins), false);
		}
		Charge existing = find(key).orElseThrow(() -> new IllegalStateException("Key " + key + " has no row"));
		if (!existing.isVoid() && !(showId.equals(existing.showId()) && payerRef.equals(existing.payerRef())
				&& Integer.valueOf(amountCoins).equals(existing.amountCoins()))) {
			throw new KeyReusedException(key);
		}
		return new ChargeOutcome(existing, true);
	}

	/** The row for the key: a charge (charged or refunded) or a void. */
	public Optional<Charge> find(UUID key) {
		return this.database.jdbc().sql(FIND_CHARGE).param("key", key).query(PretendBank::charge).optional();
	}

	/** The payer's charges in a show, oldest first, refunded ones included. */
	public List<Charge> payerCharges(String payerRef, UUID showId) {
		return this.database.jdbc()
			.sql(PAYER_CHARGES)
			.param("payerRef", payerRef)
			.param("showId", showId)
			.query(PretendBank::charge)
			.list();
	}

	/**
	 * Voids the key: inserts a tombstone unless the key already has a row, then returns whichever row
	 * exists. If a charge got there first, the answer is that charge, and the caller settles it; if
	 * the void got there first, any later charge with the key is refused. A void never changes a
	 * charge.
	 */
	public ChargeOutcome voidKey(UUID key) {
		long now = this.clock.millis();
		return this.database.inTransaction(() -> {
			int rows = this.database.jdbc()
				.sql(INSERT_VOID)
				.param("id", UUID.randomUUID())
				.param("key", key)
				.param("nowWallMs", now)
				.update();
			Charge row = this.database.jdbc()
				.sql(FIND_CHARGE)
				.param("key", key)
				.query(PretendBank::charge)
				.single();
			return new ChargeOutcome(row, rows == 0);
		});
	}

	/**
	 * Refunds the key's charge, once: a second refund returns the first. The refund's callback is
	 * queued in the same transaction, sometimes ahead of the charge's own callback (6.4).
	 * @return the refund, or why there is none
	 */
	public RefundResult refund(UUID key) {
		long now = this.clock.millis();
		return this.database.inTransaction(() -> {
			Optional<Charge> locked = this.database.jdbc()
				.sql(LOCK_CHARGE)
				.param("key", key)
				.query(PretendBank::charge)
				.optional();
			if (locked.isEmpty()) {
				return new RefundResult(null, RefundRefused.NO_SUCH_CHARGE);
			}
			Charge charge = locked.get();
			if (charge.isVoid()) {
				return new RefundResult(null, RefundRefused.CHARGE_VOIDED);
			}
			UUID refundId = UUID.randomUUID();
			int rows = this.database.jdbc()
				.sql(INSERT_REFUND)
				.param("id", refundId)
				.param("chargeId", charge.chargeId())
				.param("nowWallMs", now)
				.update();
			if (rows == 0) {
				UUID existing = this.database.jdbc()
					.sql(FIND_REFUND)
					.param("chargeId", charge.chargeId())
					.query(UUID.class)
					.single();
				return new RefundResult(new Refund(existing, charge.chargeId(), key, true), null);
			}
			this.database.jdbc().sql(MARK_REFUNDED).param("chargeId", charge.chargeId()).update();
			insertEvent(charge.chargeId(), REFUND_EVENT, refundId, refundEventDue(charge, now));
			return new RefundResult(new Refund(refundId, charge.chargeId(), key, false), null);
		});
	}

	/** A refund, or why there is none. */
	public record RefundResult(@Nullable Refund refund, @Nullable RefundRefused refused) {
	}

	/**
	 * When a refund's callback is due: 2 s after the refund, as for a charge. If the charge's own
	 * callback has not gone yet, then for about half of all keys (fixed by the key, so a test can
	 * find both kinds) the refund's is due just before it, so the engine hears of the refund first.
	 */
	long refundEventDue(Charge charge, long now) {
		long due = now + this.settings.firstCallback().toMillis();
		Optional<long[]> chargeEvent = this.database.jdbc()
			.sql(CHARGE_EVENT_OF)
			.param("chargeId", charge.chargeId())
			.query((rs, row) -> new long[] { rs.getLong("due_at"), rs.getInt("copies_sent") })
			.optional();
		if (chargeEvent.isPresent() && chargeEvent.get()[1] == 0 && refundEventFirst(charge.key())) {
			return Math.min(due, chargeEvent.get()[0] - 1);
		}
		return due;
	}

	/** Whether a refund's callback goes ahead of its charge's, for this key: about one key in two. */
	public static boolean refundEventFirst(UUID key) {
		return new SplittableRandom(key.getMostSignificantBits() ^ key.getLeastSignificantBits()).nextBoolean();
	}

	private void insertEvent(UUID chargeId, String kind, @Nullable UUID refundId, long dueAt) {
		this.database.jdbc()
			.sql(INSERT_EVENT)
			.param("eventId", UUID.randomUUID())
			.param("chargeId", chargeId)
			.param("kind", kind)
			.param("refundId", refundId)
			.param("dueAt", dueAt)
			.update();
	}

	static Charge charge(ResultSet rs, int row) throws SQLException {
		Integer amount = rs.getObject("amount_coins", Integer.class);
		return new Charge(Objects.requireNonNull(rs.getObject("id", UUID.class)),
				Objects.requireNonNull(rs.getObject("key", UUID.class)),
				rs.getString("status").toLowerCase(Locale.ROOT), rs.getObject("show_id", UUID.class),
				rs.getString("payer_ref"), amount);
	}

}
