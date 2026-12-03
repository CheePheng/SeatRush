package dev.seatrush.engine.seats;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

import dev.seatrush.engine.payments.PaymentSettings;
import dev.seatrush.engine.payments.PaymentStatus;
import dev.seatrush.engine.payments.RefundReason;
import dev.seatrush.engine.payments.SettledBy;
import org.jspecify.annotations.Nullable;

/**
 * What the payment rules of ARCHITECTURE.md 6.4 say should happen, in plain Java, one step at a
 * time, on top of the seat model ({@link SeatModel}), for the model test's pay, retry, callback and
 * reconcile steps (M4, from M3's review). It follows {@code PaymentService} step by step: the
 * idempotency key, the hold's one live payment, the bank call or, once the hold is gone, the look for
 * an earlier charge and the void, {@code settle()} with its sale, and the refund; Pretend Bank's
 * ledger, with its events (two copies each); the callbacks; and the reconciler's lease, its look at
 * the bank and its void after 30 s.
 *
 * <p>Steps run one after another, the wall clock moves only when a step moves it, and the bank calls
 * fail only where a step says so (the answer lost after the bank charged, or the call dropped before
 * it), so every outcome is fixed and the model can say it in advance. Ids the engine makes (a new
 * payment's) are given to the model by the test, as the hold ids are.
 */
final class PaymentModel {

	/** A bank call's fault for the step. */
	enum Fault {

		NONE,

		/** The bank charges, and its answer is lost: the engine sees a timeout. */
		ANSWER_LOST,

		/** The call never reaches the bank. */
		DROPPED

	}

	/** Pretend Bank's row for a key. */
	enum BankRow {

		CHARGED, REFUNDED, VOIDED

	}

	/** A payment, with the fields the test compares with its row. */
	static final class Payment {

		final UUID id;

		final UUID holdId;

		final UUID buyerId;

		final int seatId;

		final long createdAtWallMs;

		PaymentStatus status = PaymentStatus.PENDING;

		boolean timedOut;

		@Nullable SettledBy settledBy;

		@Nullable RefundReason refundReason;

		@Nullable Boolean retryFoundCharge;

		long nextCheckAt;

		@Nullable Long settledAtWallMs;

		Payment(UUID id, UUID holdId, UUID buyerId, int seatId, long createdAtWallMs) {
			this.id = id;
			this.holdId = holdId;
			this.buyerId = buyerId;
			this.seatId = seatId;
			this.createdAtWallMs = createdAtWallMs;
		}

		boolean open() {
			return this.status == PaymentStatus.PENDING || this.status == PaymentStatus.UNKNOWN;
		}

		/** As the test reads the row: the check time only while the payment is open. */
		Map<String, Object> row() {
			Map<String, Object> row = new TreeMap<>();
			row.put("status", this.status.name());
			row.put("timedOut", this.timedOut);
			row.put("settledBy", (this.settledBy != null) ? this.settledBy.apiName() : "-");
			row.put("refundReason", (this.refundReason != null) ? this.refundReason.dbName() : "-");
			row.put("retryFoundCharge", (this.retryFoundCharge != null) ? this.retryFoundCharge.toString() : "-");
			row.put("nextCheckAt", open() ? this.nextCheckAt : -1L);
			row.put("settledAt", (this.settledAtWallMs != null) ? this.settledAtWallMs : -1L);
			return row;
		}

	}

	/** One of the bank's events, with the copies it has still to send. */
	static final class Event {

		final String kind;

		final UUID key;

		int copiesSent;

		boolean recorded;

		Event(String kind, UUID key) {
			this.kind = kind;
			this.key = key;
		}

	}

	/** An idempotency key: who used it, for which hold, what it made, and its answer once final. */
	static final class Key {

		final UUID buyerId;

		final UUID holdId;

		@Nullable UUID resource;

		@Nullable Map<String, Object> answer;

		Key(UUID buyerId, UUID holdId) {
			this.buyerId = buyerId;
			this.holdId = holdId;
		}

	}

	static final String CHARGE_EVENT = "charge.succeeded";

	static final String REFUND_EVENT = "charge.refunded";

	private final SeatModel seats;

	private final PaymentSettings settings;

	private final Hall hall;

	private final Map<UUID, Payment> payments = new LinkedHashMap<>();

	private final Map<UUID, BankRow> bank = new LinkedHashMap<>();

	private final List<Event> events = new ArrayList<>();

	private final Map<String, Key> keys = new HashMap<>();

	private long wallMs;

	// For the step in progress.
	private Fault fault = Fault.NONE;

	private Supplier<UUID> newPaymentId = UUID::randomUUID;

	PaymentModel(SeatModel seats, PaymentSettings settings, Hall hall, long wallMs) {
		this.seats = seats;
		this.settings = settings;
		this.hall = hall;
		this.wallMs = wallMs;
	}

	long wallMs() {
		return this.wallMs;
	}

	List<Event> pendingEvents() {
		return this.events.stream().filter((event) -> event.copiesSent < 2).toList();
	}

	/** The payments, as the test reads their rows. */
	Map<UUID, Map<String, Object>> paymentRows() {
		Map<UUID, Map<String, Object>> rows = new TreeMap<>();
		this.payments.values().forEach((payment) -> rows.put(payment.id, payment.row()));
		return rows;
	}

	/** The bank's rows for the show's keys. */
	Map<UUID, String> bankRows() {
		Map<UUID, String> rows = new TreeMap<>();
		this.bank.forEach((key, row) -> rows.put(key, row.name()));
		return rows;
	}

	/** The bank's events: key, kind and copies sent. */
	List<String> eventRows() {
		return this.events.stream()
			.map((event) -> event.key + " " + event.kind + " " + event.copiesSent)
			.sorted()
			.toList();
	}

	Map<UUID, Payment> payments() {
		return this.payments;
	}

	/** Whether the hold has a payment the bank may still charge: a release is refused (6.3). */
	boolean paymentInProgress(UUID holdId) {
		return this.payments.values().stream().anyMatch((payment) -> payment.holdId.equals(holdId) && payment.open());
	}

	// The pay request.

	/**
	 * A pay request with this key, for this hold.
	 * @param fault what happens to the request's first charge call, if it makes one
	 * @param newPaymentId the id of the payment the request makes, if it makes one
	 * @return the answer, as {@link #answer} reads one
	 */
	Map<String, Object> pay(String keyName, UUID buyerId, UUID holdId, long now, Fault fault,
			Supplier<UUID> newPaymentId) {
		this.fault = fault;
		this.newPaymentId = newPaymentId;
		Key key = this.keys.get(keyName);
		if (key != null && key.answer != null) {
			Map<String, Object> replay = new TreeMap<>(key.answer);
			replay.put("replayed", true);
			return replay;
		}
		if (key == null) {
			key = new Key(buyerId, holdId);
			this.keys.put(keyName, key);
		}
		Payment payment;
		boolean created;
		if (key.resource != null) {
			payment = Objects.requireNonNull(this.payments.get(key.resource));
			created = false;
		}
		else {
			Payment opened = open(key, buyerId, holdId, now);
			if (opened == null) {
				return done(key, holdExpired(null, null));
			}
			payment = opened;
			created = (payment.status == PaymentStatus.PENDING);
		}
		return drive(key, buyerId, payment, created, now);
	}

	/**
	 * The hold's live payment, taken as the key's own; else a new payment if the buyer holds the seat
	 * with time left; else null (the hold is gone).
	 */
	private @Nullable Payment open(Key key, UUID buyerId, UUID holdId, long now) {
		Payment live = liveFor(holdId, buyerId);
		if (live != null) {
			key.resource = live.id;
			return live;
		}
		SeatModel.Seat seat = this.seats.heldWithTimeLeft(holdId, buyerId, now);
		if (seat == null) {
			return null;
		}
		Payment payment = new Payment(this.newPaymentId.get(), holdId, buyerId, seat.id, this.wallMs);
		payment.nextCheckAt = this.wallMs + this.settings.recheckAfter().toMillis();
		this.payments.put(payment.id, payment);
		key.resource = payment.id;
		return payment;
	}

	private @Nullable Payment liveFor(UUID holdId, UUID buyerId) {
		return this.payments.values()
			.stream()
			.filter((payment) -> payment.holdId.equals(holdId) && payment.buyerId.equals(buyerId)
					&& payment.status != PaymentStatus.CANCELLED)
			.findFirst()
			.orElse(null);
	}

	private Map<String, Object> drive(Key key, UUID buyerId, Payment start, boolean created, long now) {
		Payment payment = start;
		boolean firstCall = created;
		for (int round = 0; round < 4; round++) {
			if (payment.status == PaymentStatus.CANCELLED) {
				Payment opened = open(key, buyerId, payment.holdId, now);
				if (opened == null) {
					return done(key, holdExpired(payment.id, null));
				}
				payment = opened;
				firstCall = (payment.status == PaymentStatus.PENDING && !this.bank.containsKey(payment.id));
				continue;
			}
			if (!payment.open()) {
				return answerSettled(key, payment);
			}
			boolean replayed;
			BankRow row;
			if (firstCall || this.seats.heldUntilOfHold(payment.holdId) != null) {
				Fault taken = this.fault;
				this.fault = Fault.NONE;
				if (taken == Fault.DROPPED) {
					return bankFailed(key, payment, "bank_error");
				}
				replayed = this.bank.containsKey(payment.id);
				if (!replayed) {
					this.bank.put(payment.id, BankRow.CHARGED);
					this.events.add(new Event(CHARGE_EVENT, payment.id));
				}
				row = this.bank.get(payment.id);
				if (taken == Fault.ANSWER_LOST) {
					return bankFailed(key, payment, "bank_timeout");
				}
			}
			else {
				// The hold is gone: look for an earlier try's charge, or void the key.
				replayed = false;
				row = this.bank.get(payment.id);
				if (row == null) {
					row = BankRow.VOIDED;
					this.bank.put(payment.id, row);
				}
			}
			if (row == BankRow.VOIDED) {
				payment.status = PaymentStatus.CANCELLED;
				firstCall = false;
				continue;
			}
			if (row != BankRow.CHARGED) {
				throw new IllegalStateException("The model has key " + payment.id + " " + row + " for an open payment");
			}
			settle(payment, firstCall ? SettledBy.ANSWER : SettledBy.RETRY, replayed, now);
			return answerSettled(key, payment);
		}
		throw new IllegalStateException("The model voided the hold's payments again and again");
	}

	/** Step 4 of 6.4: the payment becomes UNKNOWN and the key retryable; {@code 202}. */
	private Map<String, Object> bankFailed(Key key, Payment payment, String reason) {
		if (!payment.open()) {
			throw new IllegalStateException("A bank call failed for a settled payment in a sequential model");
		}
		payment.status = PaymentStatus.UNKNOWN;
		payment.timedOut = true;
		payment.nextCheckAt = this.wallMs + this.settings.recheckAfter().toMillis();
		key.answer = null;
		Map<String, Object> answer = new TreeMap<>();
		answer.put("status", 202);
		answer.put("paymentId", payment.id.toString());
		answer.put("reason", reason);
		answer.put("staged", false);
		answer.put("heldUntilMs", this.seats.heldUntilOfHold(payment.holdId));
		answer.put("replayed", false);
		return answer;
	}

	/** {@code settle()}: sells the seat, or owes a refund; a settled payment keeps its outcome. */
	private void settle(Payment payment, SettledBy source, boolean replayed, long now) {
		if (!payment.open()) {
			return;
		}
		Object sale = this.seats.sell(payment.holdId, payment.seatId, payment.buyerId, payment.id, now);
		payment.settledBy = source;
		payment.settledAtWallMs = this.wallMs;
		if (sale instanceof SeatModel.Ticket) {
			payment.status = PaymentStatus.CAPTURED;
			payment.retryFoundCharge = (source == SettledBy.RETRY) ? replayed : null;
			return;
		}
		RefundReason reason;
		if (sale instanceof Sale.HoldGone) {
			reason = RefundReason.HOLD_LOST;
		}
		else if (sale == TicketRefusedException.Reason.BUYER_HAS_TICKET) {
			reason = RefundReason.BUYER_HAS_TICKET;
		}
		else {
			throw new IllegalStateException("The model refused a ticket for " + sale);
		}
		payment.status = PaymentStatus.REFUND_DUE;
		payment.refundReason = reason;
		payment.nextCheckAt = this.wallMs;
		// Every path that finds the hold gone refunds at once, and the bank answers here.
		refund(payment);
	}

	/** The bank refunds the charge, and the payment is {@code REFUNDED}. */
	private void refund(Payment payment) {
		if (this.bank.get(payment.id) == BankRow.CHARGED) {
			this.bank.put(payment.id, BankRow.REFUNDED);
			this.events.add(new Event(REFUND_EVENT, payment.id));
		}
		payment.status = PaymentStatus.REFUNDED;
	}

	/** The final answer for a settled payment, stored with the key. */
	private Map<String, Object> answerSettled(Key key, Payment payment) {
		Map<String, Object> answer = new TreeMap<>();
		answer.put("paymentId", payment.id.toString());
		switch (payment.status) {
			case CAPTURED -> {
				answer.put("status", 201);
				answer.put("chargeCount", chargeCount(payment.buyerId));
				answer.put("recoveredFromTimeout", payment.timedOut);
				answer.put("settledBy", Objects.requireNonNull(payment.settledBy).apiName());
				answer.put("retryFoundCharge", payment.retryFoundCharge);
				answer.put("seatId", payment.seatId);
				answer.put("block", this.hall.block(payment.seatId));
				answer.put("boughtAtServerMs", payment.settledAtWallMs);
			}
			case REFUNDED -> answer.putAll((payment.refundReason == RefundReason.HOLD_LOST)
					? holdExpired(payment.id, "refunded") : problem("payment_refunded", payment.id, "refunded"));
			default -> throw new IllegalStateException("The model answers for a payment that is " + payment.status);
		}
		answer.put("replayed", false);
		return done(key, answer);
	}

	/** The buyer's net charges at the bank in the show: {@code chargeCount}. */
	private int chargeCount(UUID buyerId) {
		int count = 0;
		for (Map.Entry<UUID, BankRow> row : this.bank.entrySet()) {
			Payment payment = this.payments.get(row.getKey());
			if (row.getValue() == BankRow.CHARGED && payment != null && payment.buyerId.equals(buyerId)) {
				count++;
			}
		}
		return count;
	}

	private static Map<String, Object> holdExpired(@Nullable UUID paymentId, @Nullable String refund) {
		return problem("hold_expired", paymentId, refund);
	}

	private static Map<String, Object> problem(String code, @Nullable UUID paymentId, @Nullable String refund) {
		Map<String, Object> answer = new TreeMap<>();
		answer.put("status", 409);
		answer.put("code", code);
		answer.put("paymentId", (paymentId != null) ? paymentId.toString() : null);
		answer.put("refund", refund);
		answer.put("replayed", false);
		return answer;
	}

	private static Map<String, Object> done(Key key, Map<String, Object> answer) {
		key.answer = answer;
		return answer;
	}

	// The callbacks.

	/**
	 * One copy of an event reaches the engine (6.4, step 6): the first copy records it and acts, a
	 * later one changes nothing.
	 * @return whether this copy was the first
	 */
	boolean deliver(Event event, long now) {
		event.copiesSent++;
		if (event.recorded) {
			return false;
		}
		event.recorded = true;
		Payment payment = Objects.requireNonNull(this.payments.get(event.key));
		if (CHARGE_EVENT.equals(event.kind)) {
			settle(payment, SettledBy.CALLBACK, false, now);
		}
		// A refund's event finds the payment refunded already: the request or the reconciler that owed
		// the refund made it, and the bank answered.
		return true;
	}

	// The reconciler.

	/**
	 * The wall clock moves on, then the reconciler leases every payment of the show that is due, once,
	 * and takes each as far as the bank allows.
	 */
	void reconcile(long advanceMs, long now) {
		this.wallMs += advanceMs;
		List<Payment> due = this.payments.values()
			.stream()
			.filter((payment) -> (payment.open() || payment.status == PaymentStatus.REFUND_DUE)
					&& payment.nextCheckAt <= this.wallMs)
			.sorted(Comparator.comparingLong((Payment payment) -> payment.nextCheckAt))
			.toList();
		for (Payment payment : due) {
			payment.nextCheckAt = this.wallMs + this.settings.leaseFor().toMillis();
			if (payment.status == PaymentStatus.REFUND_DUE) {
				refund(payment);
				continue;
			}
			BankRow row = this.bank.get(payment.id);
			if (row == null) {
				if (this.wallMs - payment.createdAtWallMs < this.settings.voidAfter().toMillis()) {
					continue;
				}
				row = BankRow.VOIDED;
				this.bank.put(payment.id, row);
			}
			if (row == BankRow.VOIDED) {
				payment.status = PaymentStatus.CANCELLED;
			}
			else if (row == BankRow.CHARGED) {
				settle(payment, SettledBy.RECONCILER, false, now);
			}
			else {
				throw new IllegalStateException("The model has key " + payment.id + " refunded for an open payment");
			}
		}
	}

}
