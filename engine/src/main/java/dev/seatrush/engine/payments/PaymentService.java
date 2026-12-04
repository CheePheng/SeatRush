package dev.seatrush.engine.payments;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

import dev.seatrush.engine.payments.IdempotencyStore.Claim;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.Sale;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.ShowSeats;
import dev.seatrush.engine.seats.Ticket;
import dev.seatrush.engine.seats.TicketRefusedException;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Payments taken once (ARCHITECTURE.md 6.4): the pay request, {@link #settle}, {@link #cancel},
 * refunds and the bank's callbacks. The reconciler ({@link PaymentReconciler}) is the fourth path.
 *
 * <p>All four paths that can finish a payment, the bank's answer, the visitor's retry, the bank's
 * callback and the reconciler, call {@link #settle}, which locks the payment row first and changes
 * nothing if another path has settled it (D36). Every state move is a conditional update, so states
 * only move forward and a duplicate signal does nothing.
 *
 * <p>Every method here runs its own short transactions and refuses to run inside one; the bank is
 * called between them, never inside one ({@link BankClient}). Nothing that keeps a seat's lock waits
 * for another seat's (6.3): {@link #settle} locks the payment, then the one seat it sells; the pay
 * request locks the hold's seat, then records the payment.
 */
@Service
public class PaymentService {

	static final String COLUMNS = """
			id, show_id, buyer_id, hold_id, seat_id, amount_coins, status, staged, timed_out, settled_by,
			refund_reason, attempts, created_at_wall_ms, next_check_at, settled_at_wall_ms, retry_found_charge""";

	static final String FIND = "SELECT " + COLUMNS + " FROM payments WHERE id = :id";

	/** Step 1 of settle(): a second settle of the same payment waits here, then reads the newest row. */
	static final String LOCK = FIND + " FOR UPDATE";

	/** The hold's live payment, if any: one per hold, whatever keys the client sends. */
	static final String LIVE_FOR_HOLD = "SELECT " + COLUMNS
			+ " FROM payments WHERE show_id = :showId AND hold_id = :holdId AND buyer_id = :buyerId AND status <> 'CANCELLED'";

	/**
	 * The buyer's hold, with time left, locked while its payment is recorded: a release waits for
	 * this lock, then sees the payment and refuses (6.3). {@code FOR NO KEY UPDATE}, an update's own
	 * lock, so foreign-key checks of rows that refer to the seat do not wait for it.
	 */
	static final String LOCK_HOLD = """
			SELECT seat_id FROM seats
			 WHERE show_id = :showId AND hold_id = :holdId AND held_by = :buyerId
			   AND status = 'HELD' AND held_until_ms > :now
			 FOR NO KEY UPDATE""";

	static final String INSERT = """
			INSERT INTO payments (id, show_id, buyer_id, hold_id, seat_id, amount_coins, staged, created_at_wall_ms,
			                      next_check_at)
			VALUES (:id, :showId, :buyerId, :holdId, :seatId, :amountCoins, :staged, :nowWallMs, :nextCheckAt)""";

	/**
	 * A bank call timed out or failed while the payment was open: the only statement that sets
	 * {@code timed_out}, so {@code recoveredFromTimeout} is fixed once the payment is settled. A retry
	 * that times out finds it UNKNOWN already.
	 */
	static final String TO_UNKNOWN = """
			UPDATE payments SET status = 'UNKNOWN', timed_out = true, next_check_at = :nextCheckAt
			 WHERE id = :id AND status IN ('PENDING', 'UNKNOWN')""";

	/**
	 * Captured. A retry's capture also records whether its bank call found the charge an earlier try
	 * had made (the bank's {@code replayed}), or made it: {@code retryFoundCharge} (from M3's second
	 * review). Every other path leaves it null.
	 */
	static final String TO_CAPTURED = """
			UPDATE payments
			   SET status = 'CAPTURED', settled_by = :settledBy, settled_at_wall_ms = :nowWallMs,
			       retry_found_charge = CASE WHEN :settledBy = 'retry' THEN :replayed END
			 WHERE id = :id AND status IN ('PENDING', 'UNKNOWN')
			RETURNING """ + " " + COLUMNS;

	/** The hold is gone, or the ticket refused: refund. The reconciler may take it at once. */
	static final String TO_REFUND_DUE = """
			UPDATE payments
			   SET status = 'REFUND_DUE', settled_by = :settledBy, refund_reason = :reason,
			       settled_at_wall_ms = :nowWallMs, next_check_at = :nowWallMs
			 WHERE id = :id AND status IN ('PENDING', 'UNKNOWN')
			RETURNING """ + " " + COLUMNS;

	/** Only after the bank has confirmed a void. */
	static final String TO_CANCELLED = """
			UPDATE payments SET status = 'CANCELLED' WHERE id = :id AND status IN ('PENDING', 'UNKNOWN')
			RETURNING """ + " " + COLUMNS;

	static final String TO_REFUNDED = """
			UPDATE payments SET status = 'REFUNDED' WHERE id = :id AND status = 'REFUND_DUE'
			RETURNING """ + " " + COLUMNS;

	static final String INSERT_REFUND = """
			INSERT INTO refunds (id, payment_id, bank_refund_id, reason)
			VALUES (:id, :paymentId, :bankRefundId, :reason)""";

	static final String TICKET_OF = """
			SELECT show_id, seat_id, id, buyer_id, payment_id, issued_at_ms FROM tickets WHERE payment_id = :paymentId""";

	static final String HELD_UNTIL = """
			SELECT held_until_ms FROM seats WHERE show_id = :showId AND hold_id = :holdId AND status = 'HELD'""";

	/** Each callback is recorded once; only a new row goes on (6.4, step 6). */
	static final String RECORD_EVENT = """
			INSERT INTO payment_events (event_id, payment_id, kind, received_at_ms)
			VALUES (:eventId, :paymentId, :kind, :receivedAtMs)
			ON CONFLICT (event_id) DO NOTHING""";

	static final String ONE_LIVE_PER_HOLD = "payments_one_live_per_hold";

	private static final Logger logger = LoggerFactory.getLogger(PaymentService.class);

	private final JdbcClient jdbc;

	private final TransactionTemplate transactions;

	private final SeatService seats;

	private final OpenShows openShows;

	private final IdempotencyStore idempotency;

	private final BankClient bank;

	private final PaymentSettings settings;

	private final Clock clock;

	private final JsonMapper json;

	public PaymentService(JdbcClient jdbc, TransactionTemplate transactions, SeatService seats, OpenShows openShows,
			IdempotencyStore idempotency, BankClient bank, PaymentSettings settings, Clock clock, JsonMapper json) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.seats = seats;
		this.openShows = openShows;
		this.idempotency = idempotency;
		this.bank = bank;
		this.settings = settings;
		this.clock = clock;
		this.json = json;
	}

	/**
	 * A pay request (6.4, "How a payment runs"). It claims the idempotency key; records a
	 * {@code PENDING} payment for the hold and commits; calls the bank outside any transaction;
	 * and settles the charge. A timeout, or any failure to get the bank's answer, moves the payment to
	 * {@code UNKNOWN}, leaves the key free for a retry and answers {@code 202}. A retry with the same
	 * key finds the payment through its key, asks the bank again with the same bank key, and settles
	 * what the bank says; if the hold is gone, it makes no new charge, and settles an earlier try's
	 * charge or voids the key. If the bank says the key was voided, the payment is cancelled and, if
	 * the hold is still the buyer's, a new payment (a new bank key) is made for it.
	 * @param idempotencyKey the client's key for this action; a retry sends the same one
	 * @param staged whether the payment's first bank call carries the staging header (the
	 * visitor's first payment in a show, and some bots' payments); a retry never does
	 * @return the answer as the API sends it, stored with the key if it is final
	 */
	public PaymentAnswer pay(ShowSeats show, UUID buyerId, String idempotencyKey, PaymentRequest request,
			boolean staged) {
		requireNoTransaction("pay");
		return claimed(show.showId(), buyerId, idempotencyKey, request,
				(owned) -> attempt(show, buyerId, request, staged, owned));
	}

	/**
	 * A pay request once the show is over: ending, or ended (added after M5's review). The key decides
	 * first, as for a running show (D12): its stored answer is replayed, a key still claimed is
	 * {@code 409 request_in_progress}, another request with it {@code 422}. A key that made a payment and
	 * was left retryable (a {@code 202}) resumes the work, so "Try again" after the callback or the
	 * reconciler captured the payment returns the ticket (Section 4, "Payment with the staged timeout").
	 * But the show takes no new payment and makes no new charge: a key that made none, or whose payment
	 * was cancelled, answers {@code 410 show_ended}; an open payment settles the charge an earlier try
	 * made, or voids the key, as a retry does for a hold that is gone. Each answer is stored with the
	 * key, as a final answer on a running show is.
	 * @param hall the show's hall, for the ticket
	 * @param endReason why the show ended, for {@code show_ended}
	 */
	public PaymentAnswer payAfterEnd(UUID showId, Hall hall, UUID buyerId, String idempotencyKey,
			PaymentRequest request, @Nullable String endReason) {
		requireNoTransaction("payAfterEnd");
		return claimed(showId, buyerId, idempotencyKey, request,
				(owned) -> resumeAfterEnd(showId, hall, buyerId, owned, endReason));
	}

	/** Claims the pay request's key (D12, Section 5), and runs {@code work} if this request now holds it. */
	private PaymentAnswer claimed(UUID showId, UUID buyerId, String idempotencyKey, PaymentRequest request,
			Function<Claim.Owned, PaymentAnswer> work) {
		String methodPath = "POST /api/v1/shows/" + showId + "/payments";
		Claim claim = this.idempotency.claim(buyerId.toString(), idempotencyKey, methodPath,
				IdempotencyStore.hash(methodPath, canonicalBody(request)));
		return switch (claim) {
			case Claim.Replay replay -> new PaymentAnswer(replay.status(), replay.body(), true);
			case Claim.InProgress _ -> requestInProgress();
			// Not stored: the key belongs to the other request.
			case Claim.Reused _ -> answer(problem(422, "idempotency_key_reused", "Idempotency key reused",
					"This key was already used for a different request."));
			case Claim.Owned owned -> work.apply(owned);
		};
	}

	/**
	 * Settles a payment the bank has charged (6.4, D36): one short transaction that locks the payment
	 * first. If another path has settled it already, its outcome is returned and nothing changes.
	 * Otherwise the seat is sold ({@link SeatService#sell}, in this transaction) and the payment
	 * {@code CAPTURED}; or, if the hold is gone, it becomes {@code REFUND_DUE} and the caller refunds
	 * it outside the transaction. If the database refuses the ticket, the transaction rolls back and
	 * the constraint decides: this payment's own ticket is returned; a seat or a buyer that already
	 * has a ticket from another payment means a refund.
	 * @param charge what the bank said: a charge with the payment's id as its key
	 * @param source which path learned of the charge
	 */
	public Settlement settle(UUID paymentId, BankCharge charge, SettledBy source) {
		requireNoTransaction("settle");
		if (!paymentId.equals(charge.key())) {
			throw new IllegalArgumentException("The charge's key " + charge.key() + " is not payment " + paymentId);
		}
		if (charge.isVoid()) {
			throw new IllegalArgumentException("Key " + paymentId + " is a void, not a charge: cancel the payment");
		}
		try {
			return inTransaction((status) -> settleLocked(paymentId, charge, source));
		}
		catch (TicketRefusedException ex) {
			// The sale rolled back; decide from the constraint, in a new transaction.
			return inTransaction((status) -> afterTicketRefused(paymentId, charge, ex.reason(), source));
		}
	}

	/**
	 * Cancels a payment the bank has confirmed it never charged: its key is voided at the bank, a
	 * tombstone that refuses any later charge. Moves {@code PENDING | UNKNOWN -> CANCELLED}; a payment
	 * already settled keeps its outcome.
	 */
	public Settlement cancel(UUID paymentId) {
		requireNoTransaction("cancel");
		return inTransaction((status) -> {
			Payment payment = lock(paymentId);
			if (!payment.status().open()) {
				return outcome(payment);
			}
			return new Settlement.Cancelled(move(TO_CANCELLED, payment.id(), Map.of()));
		});
	}

	/**
	 * Records a refund the bank has confirmed: {@code REFUND_DUE -> REFUNDED}, with its
	 * {@code refunds} row. A payment in any other state keeps its outcome.
	 */
	public Settlement completeRefund(UUID paymentId, UUID bankRefundId) {
		requireNoTransaction("completeRefund");
		return inTransaction((status) -> {
			Payment payment = lock(paymentId);
			if (payment.status() != PaymentStatus.REFUND_DUE) {
				return outcome(payment);
			}
			RefundReason reason = Objects.requireNonNull(payment.refundReason());
			this.jdbc.sql(INSERT_REFUND)
				.param("id", UUID.randomUUID())
				.param("paymentId", paymentId)
				.param("bankRefundId", bankRefundId)
				.param("reason", reason.dbName())
				.update();
			return new Settlement.Refunded(move(TO_REFUNDED, paymentId, Map.of()));
		});
	}

	/**
	 * Refunds a {@code REFUND_DUE} payment at the bank (keyed, so a repeat is harmless), outside any
	 * transaction, then records it. If the bank gives no answer, the payment stays {@code REFUND_DUE}
	 * and the reconciler finishes it.
	 * @param refund the bank call: the plain client on a request's path, the retrying one for the
	 * reconciler
	 */
	Settlement refundNow(Payment payment, Function<UUID, BankRefund> refund) {
		BankRefund done;
		try {
			done = refund.apply(payment.id());
		}
		catch (BankUnavailableException ex) {
			logger.info("Payment {}: the refund call failed ({}); the reconciler will finish it", payment.id(),
					ex.reason());
			return new Settlement.RefundDue(payment);
		}
		return completeRefund(payment.id(), done.refundId());
	}

	/**
	 * One copy of a bank callback (6.4, step 6). The event is recorded once; a copy that finds its
	 * event recorded changes nothing. A charge event goes on to {@link #settle} (and a refund at once
	 * if the hold is gone); a refund event to {@code REFUND_DUE -> REFUNDED}.
	 */
	public CallbackResult onBankEvent(BankCallback event) {
		requireNoTransaction("onBankEvent");
		UUID eventId = event.eventId();
		UUID key = event.chargeKey();
		String kind = event.kind();
		if (eventId == null || key == null || !(BankCallback.CHARGE.equals(kind) || BankCallback.REFUND.equals(kind))
				|| (BankCallback.REFUND.equals(kind) && event.refundId() == null)) {
			throw new IllegalArgumentException("Not a bank event: " + event);
		}
		Optional<Payment> found = find(key);
		if (found.isEmpty()) {
			return CallbackResult.unknown();
		}
		Payment payment = found.get();
		Optional<ShowSeats> show = this.openShows.find(payment.showId());
		if (show.isEmpty()) {
			return CallbackResult.unknown();
		}
		boolean recorded = this.jdbc.sql(RECORD_EVENT)
			.param("eventId", eventId)
			.param("paymentId", payment.id())
			.param("kind", kind)
			.param("receivedAtMs", show.get().clock().nowMs())
			.update() == 1;
		if (!recorded) {
			return new CallbackResult(true, false, outcome(findRequired(payment.id())));
		}
		Settlement settled;
		if (BankCallback.CHARGE.equals(kind)) {
			BankCharge charge = new BankCharge(Objects.requireNonNullElse(event.chargeId(), key), key, "charged",
					event.showId(), event.payerRef(), event.amountCoins(), false, false);
			settled = settle(payment.id(), charge, SettledBy.CALLBACK);
			if (settled instanceof Settlement.RefundDue due) {
				settled = refundNow(due.payment(), this.bank::refund);
			}
		}
		else {
			settled = completeRefund(payment.id(), Objects.requireNonNull(event.refundId()));
			if (!(settled instanceof Settlement.Refunded)) {
				logger.warn("Payment {}: a refund event for a payment that is {}", payment.id(),
						settled.payment().status());
			}
		}
		return new CallbackResult(true, true, settled);
	}

	/** The payment, as it stands. */
	public Optional<Payment> find(UUID paymentId) {
		return this.jdbc.sql(FIND).param("id", paymentId).query(PaymentService::payment).optional();
	}

	/** The payment's outcome as it stands, its ticket included. */
	public Settlement outcome(Payment payment) {
		return switch (payment.status()) {
			case CAPTURED -> new Settlement.Captured(payment, ticketOf(payment.id())
				.orElseThrow(() -> new IllegalStateException("Payment " + payment.id() + " is captured without a ticket")));
			case REFUND_DUE -> new Settlement.RefundDue(payment);
			case REFUNDED -> new Settlement.Refunded(payment);
			case CANCELLED -> new Settlement.Cancelled(payment);
			case PENDING, UNKNOWN -> new Settlement.Open(payment);
		};
	}

	// The pay request.

	private PaymentAnswer attempt(ShowSeats show, UUID buyerId, PaymentRequest request, boolean staged,
			Claim.Owned claim) {
		try {
			if (request.amountCoins() != this.settings.priceCoins()) {
				return done(claim, problem(422, "amount_mismatch", "Amount mismatch",
						"The amount is not the price of a seat, " + this.settings.priceCoins() + " coins."));
			}
			Payment payment;
			boolean created;
			UUID earlier = claim.resourceId();
			if (earlier != null) {
				payment = findRequired(earlier);
				created = false;
				// The key of an earlier request that made the payment: a retry (paymentsRetried, M4).
				show.countPaymentRetried(payment.id());
			}
			else {
				Opened opened = open(show, buyerId, request.holdId(), request.amountCoins(), staged, claim);
				switch (opened) {
					case Opened.HoldGone _ -> {
						return done(claim, holdExpired(null, null));
					}
					case Opened.LostClaim _ -> {
						return requestInProgress();
					}
					case Opened.Ready ready -> {
						payment = ready.payment();
						created = ready.created();
						if (!created) {
							// Another key for the hold's payment: a retry as well.
							show.countPaymentRetried(payment.id());
						}
					}
				}
			}
			return drive(new Stage.Live(show), buyerId, payment, created, claim);
		}
		catch (RuntimeException ex) {
			return failed(claim, ex);
		}
	}

	/**
	 * {@link #payAfterEnd}'s work once the request holds the key: the payment the key made, if any, taken
	 * to its answer without a new payment or a new charge.
	 */
	private PaymentAnswer resumeAfterEnd(UUID showId, Hall hall, UUID buyerId, Claim.Owned claim,
			@Nullable String endReason) {
		try {
			UUID earlier = claim.resourceId();
			if (earlier == null) {
				// A key that made no payment: the show takes none now.
				return done(claim, showEnded(endReason));
			}
			Payment payment = findRequired(earlier);
			// A retry, as on a running show (paymentsRetried), while this engine still has the show open.
			this.openShows.find(showId).ifPresent((show) -> show.countPaymentRetried(payment.id()));
			return drive(new Stage.Over(hall, endReason), buyerId, payment, false, claim);
		}
		catch (RuntimeException ex) {
			return failed(claim, ex);
		}
	}

	/** A pay request that failed: {@code 500 internal_error}, its id logged, the key left free for a retry. */
	private PaymentAnswer failed(Claim.Owned claim, RuntimeException ex) {
		UUID errorId = UUID.randomUUID();
		logger.error("A pay request failed: error {}", errorId, ex);
		try {
			this.idempotency.retryable(claim);
		}
		catch (RuntimeException failed) {
			// The claim then runs out on its own.
			ex.addSuppressed(failed);
		}
		Reply reply = problem(500, "internal_error", "Internal error", "Something went wrong. Try again.");
		reply.body().put("errorId", errorId.toString());
		return answer(reply);
	}

	/**
	 * The show as a pay request finds it: running ({@link Live}), or over ({@link Over}: ending or ended;
	 * added after M5's review), when the request makes no new payment and no new charge.
	 */
	private sealed interface Stage {

		/** The show's hall, for the ticket. */
		Hall hall();

		record Live(ShowSeats show) implements Stage {

			@Override
			public Hall hall() {
				return this.show.hall();
			}

		}

		record Over(Hall hall, @Nullable String endReason) implements Stage {
		}

	}

	/**
	 * Takes the payment to an answer: a new payment for a cancelled one's hold, the bank call for an
	 * open one, or the outcome of a settled one. Once the show is over ({@link Stage.Over}), a cancelled
	 * payment answers {@code 410 show_ended} instead of getting a new payment, and an open one's bank
	 * call only looks for the charge an earlier try made, or voids the key, whether its hold is there or
	 * not.
	 * @param created whether this request recorded the payment, so its bank call is the first
	 */
	private PaymentAnswer drive(Stage stage, UUID buyerId, Payment start, boolean created, Claim.Owned claim) {
		Payment payment = start;
		boolean firstCall = created;
		// A void answer is followed by a new payment; each void needs another payment to race it.
		for (int round = 0; round < 4; round++) {
			switch (payment.status()) {
				case CANCELLED -> {
					if (stage instanceof Stage.Over over) {
						return done(claim, showEnded(over.endReason()));
					}
					ShowSeats show = ((Stage.Live) stage).show();
					// Its key is voided, so it never moved money. A new payment for the hold, if it is
					// still the buyer's: a new id, so a new bank key.
					Opened opened = open(show, buyerId, payment.holdId(), payment.amountCoins(), false, claim);
					switch (opened) {
						case Opened.HoldGone _ -> {
							return done(claim, holdExpired(payment.id(), null));
						}
						case Opened.LostClaim _ -> {
							return requestInProgress();
						}
						case Opened.Ready ready -> {
							payment = ready.payment();
							firstCall = ready.created();
						}
					}
					continue;
				}
				case CAPTURED, REFUND_DUE, REFUNDED -> {
					return answerSettled(stage.hall(), claim, outcome(payment));
				}
				case PENDING, UNKNOWN -> {
					// The bank call, below.
				}
			}
			boolean stagedCall = firstCall && payment.staged();
			BankCharge charge;
			try {
				// The first call charges. A later one (a retry, or another key's request) charges only if
				// the hold is still there to sell; a request just made the payment for a hold with time
				// left, so the first call needs no look. Once the show is over, no call charges.
				charge = (stage instanceof Stage.Live && (firstCall || heldUntil(payment) != null))
						? this.bank.charge(payment.id(), payment.showId(), payment.buyerId(), payment.amountCoins(),
								stagedCall)
						: earlierChargeOrVoid(payment);
			}
			catch (BankUnavailableException ex) {
				Optional<PaymentAnswer> unknown = bankFailed(payment, ex, stagedCall, claim);
				if (unknown.isPresent()) {
					return unknown.get();
				}
				// Another path settled or cancelled it while this request waited.
				payment = findRequired(payment.id());
				firstCall = false;
				continue;
			}
			if (charge.isVoid()) {
				payment = cancel(payment.id()).payment();
				firstCall = false;
				continue;
			}
			return answerSettled(stage.hall(), claim,
					settle(payment.id(), charge, firstCall ? SettledBy.ANSWER : SettledBy.RETRY));
		}
		throw new IllegalStateException("The payments for hold " + start.holdId() + " were voided again and again");
	}

	/**
	 * The bank call for an open payment whose hold is gone: its seat was swept, or taken by another
	 * buyer, once the hold ran out (from M3's second review); and, since M5's review, for any open
	 * payment once the show is over. A seat that can no longer be sold, or a show that sells no more,
	 * gets no new charge; an earlier try may have charged the key all the same, so the bank is asked. A
	 * charge found is returned, to be settled: refunded at once if the hold is gone, sold if an over
	 * show still keeps the hold for this payment. It is returned as found ({@code replayed}), since an
	 * earlier try made it, so a retry that settles it says {@code retryFoundCharge: true}. No charge:
	 * the key is voided, a tombstone that refuses any late charge with it, and the void is returned, so
	 * the payment is cancelled and the answer is {@code hold_expired} with no refund, as for a first
	 * request after the hold ran out (or {@code show_ended} once the show is over). A late charge that
	 * reaches the bank before the void is the void's answer, and is settled.
	 */
	private BankCharge earlierChargeOrVoid(Payment payment) {
		Optional<BankCharge> found = this.bank.findCharge(payment.id());
		return found.isPresent() ? found.get().asFound() : this.bank.voidCharge(payment.id());
	}

	/**
	 * Step 4 of 6.4: the bank call timed out or failed. In one short transaction, the payment moves
	 * to {@code UNKNOWN}, to be checked again 20 s later, and the key becomes retryable; the answer is
	 * {@code 202}. Its {@code staged} is true only if this call carried the staging header and its
	 * read timed out, the one way the staged late answer ends: a call that carried the header but
	 * failed otherwise (the connection dropped, the connect timed out, a server error) failed for
	 * real, and says {@code staged: false} with {@code reason: bank_error}. If the payment had
	 * already left {@code PENDING} and {@code UNKNOWN}, another path has settled it, and nothing
	 * changes: its outcome, {@code recoveredFromTimeout} included, was fixed when it was settled.
	 * @return the {@code 202} answer, or empty if another path settled or cancelled the payment
	 */
	private Optional<PaymentAnswer> bankFailed(Payment payment, BankUnavailableException ex, boolean stagedCall,
			Claim.Owned claim) {
		long now = this.clock.millis();
		boolean unknown = inTransaction((status) -> {
			int moved = this.jdbc.sql(TO_UNKNOWN)
				.param("nextCheckAt", now + this.settings.recheckAfter().toMillis())
				.param("id", payment.id())
				.update();
			if (moved == 1) {
				this.idempotency.retryable(claim);
				return true;
			}
			return false;
		});
		if (!unknown) {
			return Optional.empty();
		}
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("paymentId", payment.id().toString());
		body.put("status", "unknown");
		body.put("reason", ex.reason());
		body.put("staged", stagedCall && ex.timedOut());
		body.put("heldUntilMs", heldUntil(payment));
		return Optional.of(answer(new Reply(202, body)));
	}

	/** The final answer for a settled payment, stored with the key. */
	private PaymentAnswer answerSettled(Hall hall, Claim.Owned claim, Settlement settlement) {
		return switch (settlement) {
			case Settlement.Captured captured -> done(claim, captured(hall, captured, chargeCount(captured.payment())));
			case Settlement.RefundDue due -> {
				// The request that finds out refunds at once (D20).
				Settlement after = refundNow(due.payment(), this.bank::refund);
				yield done(claim, refunded(after));
			}
			case Settlement.Refunded refunded -> done(claim, refunded(refunded));
			case Settlement.Cancelled cancelled -> throw new IllegalStateException(
					"Payment " + cancelled.payment().id() + " is cancelled; it gets a new payment, not an answer");
			case Settlement.Open open -> throw new IllegalStateException(
					"Payment " + open.payment().id() + " is still " + open.payment().status());
		};
	}

	/**
	 * The hold's live payment, adopted; or, if the hold is still the buyer's with time left, a new
	 * {@code PENDING} payment, committed before any bank call. Either way the key records it.
	 *
	 * <p>If the seat is not held with time left, the hold's live payment is looked for again before
	 * the answer is {@code hold_expired}: another request (another key) may have recorded a payment
	 * for the hold since the first look, and even sold the seat with it. Under Read Committed a new
	 * statement reads the newest commits; the first look's did not (from M3's second review).
	 */
	private Opened open(ShowSeats show, UUID buyerId, UUID holdId, int amountCoins, boolean staged,
			Claim.Owned claim) {
		for (int round = 0; round < 3; round++) {
			try {
				return inTransaction((status) -> {
					Optional<Payment> live = liveForHold(show, buyerId, holdId);
					if (live.isPresent()) {
						return adopt(claim, live.get());
					}
					long now = show.clock().nowMs();
					Optional<Integer> seat = this.jdbc.sql(LOCK_HOLD)
						.param("showId", show.showId())
						.param("holdId", holdId)
						.param("buyerId", buyerId)
						.param("now", now)
						.query(Integer.class)
						.optional();
					if (seat.isEmpty()) {
						Optional<Payment> since = liveForHold(show, buyerId, holdId);
						return since.isPresent() ? adopt(claim, since.get()) : new Opened.HoldGone();
					}
					UUID paymentId = UUID.randomUUID();
					long wallNow = this.clock.millis();
					this.jdbc.sql(INSERT)
						.param("id", paymentId)
						.param("showId", show.showId())
						.param("buyerId", buyerId)
						.param("holdId", holdId)
						.param("seatId", seat.get())
						.param("amountCoins", amountCoins)
						.param("staged", staged)
						.param("nowWallMs", wallNow)
						.param("nextCheckAt", wallNow + this.settings.recheckAfter().toMillis())
						.update();
					if (!this.idempotency.setResource(claim, paymentId)) {
						// The claim was taken over: leave the hold to whoever holds the key now.
						status.setRollbackOnly();
						return new Opened.LostClaim();
					}
					return new Opened.Ready(findRequired(paymentId), true);
				});
			}
			catch (DuplicateKeyException ex) {
				// Another request recorded a payment for the hold meanwhile: adopt it next round.
				if (!ONE_LIVE_PER_HOLD.equals(violatedConstraint(ex))) {
					throw ex;
				}
			}
		}
		throw new IllegalStateException("Could not record a payment for hold " + holdId);
	}

	/** The hold's live payment, if any, as committed when this statement starts. */
	private Optional<Payment> liveForHold(ShowSeats show, UUID buyerId, UUID holdId) {
		return this.jdbc.sql(LIVE_FOR_HOLD)
			.param("showId", show.showId())
			.param("holdId", holdId)
			.param("buyerId", buyerId)
			.query(PaymentService::payment)
			.optional();
	}

	/** Takes the hold's live payment as this request's own: the key records it. */
	private Opened adopt(Claim.Owned claim, Payment payment) {
		return this.idempotency.setResource(claim, payment.id()) ? new Opened.Ready(payment, false)
				: new Opened.LostClaim();
	}

	private sealed interface Opened {

		record Ready(Payment payment, boolean created) implements Opened {
		}

		record HoldGone() implements Opened {
		}

		record LostClaim() implements Opened {
		}

	}

	// settle() and its moves.

	private Settlement settleLocked(UUID paymentId, BankCharge charge, SettledBy source) {
		Payment payment = lock(paymentId);
		if (!payment.status().open()) {
			return outcome(payment);
		}
		if (!charge.isCharged()) {
			// The bank refunds only when the engine asks, from REFUND_DUE: never for an open payment.
			throw new IllegalStateException("Pretend Bank reports key " + paymentId + " as " + charge.status()
					+ " while the payment is " + payment.status());
		}
		ShowSeats show = this.openShows.find(payment.showId())
			.orElseThrow(() -> new IllegalStateException("Show " + payment.showId() + " is not open in this engine"));
		Sale sale = this.seats.sell(show, payment.holdId(), payment.seatId(), payment.buyerId(), payment.id());
		long now = this.clock.millis();
		return switch (sale) {
			case Sale.Sold sold -> new Settlement.Captured(move(TO_CAPTURED, paymentId,
					Map.of("settledBy", source.apiName(), "nowWallMs", now, "replayed", charge.replayed())), sold.ticket());
			case Sale.HoldGone _ -> new Settlement.RefundDue(move(TO_REFUND_DUE, paymentId,
					Map.of("settledBy", source.apiName(), "reason", RefundReason.HOLD_LOST.dbName(), "nowWallMs", now)));
		};
	}

	private Settlement afterTicketRefused(UUID paymentId, BankCharge charge, TicketRefusedException.Reason reason,
			SettledBy source) {
		Payment payment = lock(paymentId);
		if (!payment.status().open()) {
			return outcome(payment);
		}
		long now = this.clock.millis();
		if (reason == TicketRefusedException.Reason.PAYMENT_HAS_TICKET) {
			// The row lock should make this impossible; defence in depth (6.4, step 4).
			Ticket ticket = ticketOf(paymentId)
				.orElseThrow(() -> new IllegalStateException("Payment " + paymentId + " has a ticket and none"));
			return new Settlement.Captured(move(TO_CAPTURED, paymentId,
					Map.of("settledBy", source.apiName(), "nowWallMs", now, "replayed", charge.replayed())), ticket);
		}
		RefundReason why = (reason == TicketRefusedException.Reason.SEAT_HAS_TICKET) ? RefundReason.SEAT_HAS_TICKET
				: RefundReason.BUYER_HAS_TICKET;
		return new Settlement.RefundDue(move(TO_REFUND_DUE, paymentId,
				Map.of("settledBy", source.apiName(), "reason", why.dbName(), "nowWallMs", now)));
	}

	private Payment lock(UUID paymentId) {
		return this.jdbc.sql(LOCK)
			.param("id", paymentId)
			.query(PaymentService::payment)
			.optional()
			.orElseThrow(() -> new IllegalArgumentException("No payment " + paymentId));
	}

	/** A conditional state move that the caller's lock guarantees will match. */
	private Payment move(String statement, UUID paymentId, Map<String, Object> params) {
		JdbcClient.StatementSpec spec = this.jdbc.sql(statement).param("id", paymentId);
		for (Map.Entry<String, Object> param : params.entrySet()) {
			spec = spec.param(param.getKey(), param.getValue());
		}
		return spec.query(PaymentService::payment)
			.optional()
			.orElseThrow(() -> new IllegalStateException("Payment " + paymentId + " did not move as its lock promised"));
	}

	private Payment findRequired(UUID paymentId) {
		return find(paymentId).orElseThrow(() -> new IllegalStateException("No payment " + paymentId));
	}

	private Optional<Ticket> ticketOf(UUID paymentId) {
		return this.jdbc.sql(TICKET_OF)
			.param("paymentId", paymentId)
			.query((rs, row) -> new Ticket(rs.getString("id"), Objects.requireNonNull(rs.getObject("show_id", UUID.class)),
					rs.getInt("seat_id"), Objects.requireNonNull(rs.getObject("buyer_id", UUID.class)),
					Objects.requireNonNull(rs.getObject("payment_id", UUID.class)), rs.getLong("issued_at_ms")))
			.optional();
	}

	private @Nullable Long heldUntil(Payment payment) {
		return this.jdbc.sql(HELD_UNTIL)
			.param("showId", payment.showId())
			.param("holdId", payment.holdId())
			.query(Long.class)
			.optional()
			.orElse(null);
	}

	/**
	 * Pretend Bank's count of the buyer's charges in the show, less refunds, read after the sale: not
	 * a constant, so a double charge would show here. Null if the bank could not be asked.
	 */
	private @Nullable Integer chargeCount(Payment payment) {
		try {
			return (int) this.bank.payerCharges(payment.buyerId(), payment.showId())
				.stream()
				.filter(BankCharge::isCharged)
				.count();
		}
		catch (BankUnavailableException ex) {
			logger.info("Payment {}: chargeCount could not be read ({})", payment.id(), ex.reason());
			return null;
		}
	}

	// Answers (Section 5).

	/** An answer before it is written out: the HTTP status and the JSON body. */
	private record Reply(int status, Map<String, Object> body) {
	}

	/**
	 * {@code 201}: {@code paymentId, status, chargeCount, recoveredFromTimeout, settledBy,
	 * retryFoundCharge, ticket}.
	 */
	private static Reply captured(Hall hall, Settlement.Captured captured, @Nullable Integer chargeCount) {
		Payment payment = captured.payment();
		Ticket ticket = captured.ticket();
		Map<String, Object> ticketBody = new LinkedHashMap<>();
		ticketBody.put("ticketId", ticket.id());
		ticketBody.put("seatId", ticket.seatId());
		ticketBody.put("row", String.valueOf(hall.rowLetter(ticket.seatId())));
		ticketBody.put("number", hall.number(ticket.seatId()));
		ticketBody.put("block", hall.block(ticket.seatId()));
		ticketBody.put("boughtAtServerMs", payment.settledAtWallMs());
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("paymentId", payment.id().toString());
		body.put("status", "captured");
		body.put("chargeCount", chargeCount);
		body.put("recoveredFromTimeout", payment.timedOut());
		body.put("settledBy", Objects.requireNonNull(payment.settledBy()).apiName());
		body.put("retryFoundCharge", payment.retryFoundCharge());
		body.put("ticket", ticketBody);
		return new Reply(201, body);
	}

	/**
	 * The charge went back, or is going back: {@code 409 hold_expired} if the hold was lost, else
	 * {@code 409 payment_refunded} (layer 2 refused the ticket), with {@code refund.status}.
	 */
	private static Reply refunded(Settlement settlement) {
		Payment payment = settlement.payment();
		String refund = (settlement instanceof Settlement.Refunded) ? "refunded" : "will_refund";
		if (payment.refundReason() == RefundReason.HOLD_LOST) {
			return holdExpired(payment.id(), refund);
		}
		Reply reply = problem(409, "payment_refunded", "Payment refunded",
				"The seat could not be sold to you, so the charge is refunded.");
		reply.body().put("paymentId", payment.id().toString());
		reply.body().put("refund", Map.of("status", refund));
		return reply;
	}

	/** {@code 409 hold_expired}, with {@code refund.status} if a charge was made. */
	private static Reply holdExpired(@Nullable UUID paymentId, @Nullable String refund) {
		Reply reply = problem(409, "hold_expired", "Hold expired", "Your hold ran out, so the seat went back on sale.");
		if (paymentId != null) {
			reply.body().put("paymentId", paymentId.toString());
		}
		if (refund != null) {
			reply.body().put("refund", Map.of("status", refund));
		}
		return reply;
	}

	/**
	 * {@code 410 show_ended} with its {@code endReason}, as the API answers every action of a show that is
	 * over (Section 5): here, a pay request whose key has no payment to finish (M5's review).
	 */
	private static Reply showEnded(@Nullable String endReason) {
		Reply reply = problem(410, "show_ended", "Show ended", "This show has ended.");
		reply.body().put("endReason", endReason);
		return reply;
	}

	private PaymentAnswer requestInProgress() {
		return answer(problem(409, "request_in_progress", "Request in progress",
				"The same request is still being processed. Try again in a second."));
	}

	/** RFC 9457 problem details with a stable {@code code} (D30). */
	private static Reply problem(int status, String code, String title, String detail) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("type", "/api/v1/problems/" + code);
		body.put("title", title);
		body.put("status", status);
		body.put("detail", detail);
		body.put("code", code);
		return new Reply(status, body);
	}

	/** A final answer: stored with the key, so a retry replays it. */
	private PaymentAnswer done(Claim.Owned claim, Reply reply) {
		PaymentAnswer answer = answer(reply);
		if (!this.idempotency.done(claim, answer.status(), answer.body())) {
			logger.info("A pay request's claim was taken over; its answer was not stored");
		}
		return answer;
	}

	/** An answer that is not stored. */
	private PaymentAnswer answer(Reply reply) {
		return new PaymentAnswer(reply.status(), write(reply.body()), false);
	}

	private String write(Map<String, Object> body) {
		return this.json.writeValueAsString(body);
	}

	/** The request as hashed for its key: its fields, sorted, as JSON. */
	private String canonicalBody(PaymentRequest request) {
		Map<String, Object> fields = new TreeMap<>();
		fields.put("amountCoins", request.amountCoins());
		fields.put("holdId", request.holdId().toString());
		return write(fields);
	}

	private <T> T inTransaction(Function<TransactionStatus, T> work) {
		return Objects.requireNonNull(this.transactions.execute(work::apply));
	}

	private static void requireNoTransaction(String operation) {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException(
					operation + " runs its own short transactions and calls the bank between them, so it must not be called inside a transaction");
		}
	}

	private static @Nullable String violatedConstraint(DuplicateKeyException ex) {
		for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
			if (cause instanceof PSQLException psql) {
				ServerErrorMessage message = psql.getServerErrorMessage();
				return (message != null) ? message.getConstraint() : null;
			}
		}
		return null;
	}

	static Payment payment(ResultSet rs, int row) throws SQLException {
		String settledBy = rs.getString("settled_by");
		String refundReason = rs.getString("refund_reason");
		return new Payment(Objects.requireNonNull(rs.getObject("id", UUID.class)),
				Objects.requireNonNull(rs.getObject("show_id", UUID.class)),
				Objects.requireNonNull(rs.getObject("buyer_id", UUID.class)),
				Objects.requireNonNull(rs.getObject("hold_id", UUID.class)), rs.getInt("seat_id"),
				rs.getInt("amount_coins"), PaymentStatus.valueOf(rs.getString("status")), rs.getBoolean("staged"),
				rs.getBoolean("timed_out"), (settledBy != null) ? SettledBy.of(settledBy) : null,
				(refundReason != null) ? RefundReason.of(refundReason) : null, rs.getInt("attempts"),
				rs.getLong("created_at_wall_ms"), rs.getLong("next_check_at"),
				rs.getObject("settled_at_wall_ms", Long.class), rs.getObject("retry_found_charge", Boolean.class));
	}

}
