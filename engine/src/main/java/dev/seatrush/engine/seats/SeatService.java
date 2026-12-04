package dev.seatrush.engine.seats;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import dev.seatrush.engine.show.ShowClock;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Holds, extensions, releases, the sweep and the sale step: every change to a seat
 * (ARCHITECTURE.md 6.3 and 6.5). Each one is a conditional statement that checks the seat's
 * current state, so under Read Committed only one buyer can win a seat (layer 1); the unique
 * constraints of {@code tickets} are layer 2. A buyer holds one seat at a time, and none once they
 * have a ticket, so a buyer pays for a second seat only if layer 1 fails (see {@link #hold}).
 *
 * <p>Every statement that uses {@code :now}, the show time from the show's own clock, also filters
 * on {@code show_id = :showId} (D10), and {@code ShowFilterCheckTests} checks each one.
 *
 * <p>Each change goes into the show's stream, and each hold's commit time into memory, from a
 * {@code beforeCommit} callback: just before the commit, while the transaction still holds the
 * seat's row lock (see {@link SeatChanges} and {@link LostAttempt}).
 *
 * <p>{@link #hold}, {@link #extend}, {@link #release} and {@link #sweep} run their own short
 * transactions and refuse to run inside one. {@link #sell} is the step {@code settle()} (M3) runs
 * inside its own transaction, so it joins the caller's transaction if there is one.
 */
@Service
public class SeatService {

	/** Inserts one seat of a new show. */
	static final String CREATE_SEAT = """
			INSERT INTO seats (show_id, seat_id, best_rank) VALUES (:showId, :seatId, :bestRank)""";

	/**
	 * Frees the buyer's own hold once it has run out, so that the hold below does not meet the
	 * one-hold-per-buyer index because of it (6.3). In its own transaction, committed before the
	 * hold: in the hold's transaction, two buyers each taking the other's run-out seat would each
	 * keep the seat they freed while waiting for the other's.
	 */
	static final String FREE_OWN_EXPIRED_HOLD = """
			UPDATE seats
			   SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL
			 WHERE show_id = :showId AND held_by = :buyerId
			   AND status = 'HELD' AND held_until_ms <= :now
			RETURNING seat_id""";

	/** The seat as it is just before a hold attempt, to classify the attempt if it fails. */
	static final String READ_SEAT = """
			SELECT status, hold_id, held_by, held_until_ms
			  FROM seats
			 WHERE show_id = :showId AND seat_id = :seatId""";

	/**
	 * A hold: one conditional update (6.3, D9). 1 row: the seat is the buyer's. 0 rows: someone
	 * else holds it or bought it. A hold that has run out can be taken at once, swept or not.
	 */
	static final String HOLD = """
			UPDATE seats
			   SET status = 'HELD', hold_id = :holdId, held_by = :buyerId,
			       held_until_ms = :now + :holdMs, hold_extensions = 0
			 WHERE show_id = :showId AND seat_id = :seatId
			   AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now))""";

	/**
	 * The suggested seat's fallback (6.3): holds the best free seat left, in one statement.
	 * {@code SKIP LOCKED} passes over seats that other requests are taking at that moment.
	 */
	static final String HOLD_NEXT_BEST = """
			UPDATE seats
			   SET status = 'HELD', hold_id = :holdId, held_by = :buyerId,
			       held_until_ms = :now + :holdMs, hold_extensions = 0
			 WHERE show_id = :showId
			   AND seat_id = (SELECT seat_id FROM seats
			                   WHERE show_id = :showId
			                     AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now))
			                   ORDER BY best_rank LIMIT 1
			                   FOR UPDATE SKIP LOCKED)
			   AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now))
			RETURNING seat_id""";

	/**
	 * Whether the buyer holds a seat or has a ticket: either way a hold answers {@code already_holding}.
	 * Run after their own hold that ran out was freed, when the hold changed no row.
	 */
	static final String HOLDS_OR_HAS_TICKET = """
			SELECT EXISTS (SELECT 1 FROM seats WHERE show_id = :showId AND held_by = :buyerId AND status = 'HELD')
			    OR EXISTS (SELECT 1 FROM tickets WHERE show_id = :showId AND buyer_id = :buyerId)""";

	/**
	 * Whether the buyer has a ticket. A hold runs it in its own transaction, after the update that took
	 * the seat, and rolls the hold back if so (added after M4's second review; see {@link #hold}).
	 */
	static final String HAS_TICKET = """
			SELECT EXISTS (SELECT 1 FROM tickets WHERE show_id = :showId AND buyer_id = :buyerId)""";

	/** The best free seat: free, or held with the hold run out. The suggested seat, and {@code nextBest}. */
	static final String BEST_FREE_SEAT = """
			SELECT seat_id FROM seats
			 WHERE show_id = :showId
			   AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now))
			 ORDER BY best_rank LIMIT 1""";

	/** Adds one hold length to a hold with time left, up to the maximum number of extensions (D19). */
	static final String EXTEND = """
			UPDATE seats
			   SET held_until_ms = held_until_ms + :holdMs, hold_extensions = hold_extensions + 1
			 WHERE show_id = :showId AND hold_id = :holdId AND held_by = :buyerId
			   AND status = 'HELD' AND held_until_ms > :now AND hold_extensions < :maxExtensions
			RETURNING held_until_ms, hold_extensions""";

	/**
	 * Pushes the end of the buyer's hold ahead while the visitor is away (6.1, M5): only a hold with
	 * time left, so a hold that has run out stays on sale. Relative, so an extension made meanwhile
	 * keeps its own two minutes.
	 */
	static final String PUSH_HOLD = """
			UPDATE seats SET held_until_ms = held_until_ms + :shiftMs
			 WHERE show_id = :showId AND hold_id = :holdId AND held_by = :buyerId
			   AND status = 'HELD' AND held_until_ms > :now
			RETURNING held_until_ms""";

	/**
	 * Takes back, when the visitor returns, the part of a push the pause did not use (M5). Relative, as
	 * the push was; a hold this brings to its end runs out as any other does.
	 */
	static final String PULL_HOLD = """
			UPDATE seats SET held_until_ms = held_until_ms - :shiftMs
			 WHERE show_id = :showId AND hold_id = :holdId AND held_by = :buyerId AND status = 'HELD'
			RETURNING held_until_ms""";

	/** The buyer's hold, read after an extension failed, to say why. */
	static final String READ_HOLD = """
			SELECT held_until_ms, hold_extensions FROM seats
			 WHERE show_id = :showId AND hold_id = :holdId AND held_by = :buyerId AND status = 'HELD'""";

	/**
	 * Locks the buyer's held seat before a release. {@code FOR NO KEY UPDATE}, the lock an update
	 * takes: it waits for a payment that is being recorded for this hold (the pay path holds the same
	 * lock while it inserts the payment), and does not block the foreign-key checks of rows that
	 * refer to the seat.
	 */
	static final String LOCK_HELD_SEAT = """
			SELECT seat_id FROM seats
			 WHERE show_id = :showId AND hold_id = :holdId AND held_by = :buyerId AND status = 'HELD'
			 FOR NO KEY UPDATE""";

	/** Whether the hold has a payment the bank may still charge (6.3: a release is refused then). */
	static final String PAYMENT_IN_PROGRESS = """
			SELECT EXISTS (SELECT 1 FROM payments
			                WHERE show_id = :showId AND hold_id = :holdId AND status IN ('PENDING', 'UNKNOWN'))""";

	/** Frees the buyer's held seat, once the release has checked that no payment is in progress. */
	static final String RELEASE = """
			UPDATE seats
			   SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL
			 WHERE show_id = :showId AND hold_id = :holdId AND held_by = :buyerId AND status = 'HELD'
			RETURNING seat_id""";

	/**
	 * The sweeper (6.3): frees this show's holds that have run out, and no other show's. It skips
	 * seats that another transaction has locked ({@code SKIP LOCKED}), so it never waits for a lock
	 * while it keeps the seats it has freed. Waiting, it could deadlock with a hold that keeps the
	 * seat it is taking while it waits for the sweep to free the buyer's own seat. A seat it skips
	 * is freed by the next sweep if its hold is still run out; a hold that has run out can be taken
	 * before that anyway.
	 *
	 * <p>The subquery is an array, so it runs once, before the update, whatever plan PostgreSQL
	 * picks; as {@code IN (...)} it can be the inner side of a nested loop and run again for each
	 * row. The statement around it checks the state again, as the fallback's does. Every row the
	 * subquery locked passes that check (the subquery read it in the same snapshot, and checked its
	 * newest version when it locked it), so the sweep frees exactly the rows it locked; the check
	 * makes the outer statement use {@code :now}, so the statement check holds its show filter too.
	 */
	static final String SWEEP = """
			UPDATE seats
			   SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL
			 WHERE show_id = :showId
			   AND seat_id = ANY (ARRAY(SELECT seat_id FROM seats
			                             WHERE show_id = :showId AND status = 'HELD' AND held_until_ms <= :now
			                             FOR UPDATE SKIP LOCKED))
			   AND status = 'HELD' AND held_until_ms <= :now
			RETURNING seat_id""";

	/**
	 * The sale (6.4, step 3): {@code HELD -> SOLD} only for the same hold. A hold past its time that
	 * nothing has swept or taken yet still counts.
	 */
	static final String SELL = """
			UPDATE seats SET status = 'SOLD', sold_to = :buyerId
			 WHERE show_id = :showId AND seat_id = :seatId AND hold_id = :holdId AND status = 'HELD'""";

	/**
	 * The ticket, under the unique constraints of layer 2 (6.5). Its show time is a value, not a
	 * condition, so it is named {@code :issuedAtMs}: only statements that filter on show_id use
	 * {@code :now}.
	 */
	static final String ISSUE_TICKET = """
			INSERT INTO tickets (show_id, seat_id, id, buyer_id, payment_id, issued_at_ms)
			VALUES (:showId, :seatId, :ticketId, :buyerId, :paymentId, :issuedAtMs)""";

	/**
	 * The show's seats counted now (M4): free (a hold that has run out counts as free, so a stalled
	 * sweeper cannot stall the gate, 6.2), held with time left, and sold.
	 */
	static final String COUNTS = """
			SELECT count(*) FILTER (WHERE status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now)) AS free,
			       count(*) FILTER (WHERE status = 'HELD' AND held_until_ms > :now) AS held,
			       count(*) FILTER (WHERE status = 'SOLD') AS sold
			  FROM seats
			 WHERE show_id = :showId""";

	/**
	 * A hold as the database has it now (added after M4's review): its seat's status, whether the seat
	 * is still this hold's, and whether a payment the bank may still charge is open for the hold. One
	 * statement, so one snapshot: a sale changes the seat and the payment in one transaction, so this
	 * sees both changes or neither.
	 */
	static final String HOLD_STANDING = """
			SELECT s.status, coalesce(s.hold_id = :holdId, false) AS this_hold,
			       EXISTS (SELECT 1 FROM payments p
			                WHERE p.show_id = :showId AND p.hold_id = :holdId
			                  AND p.status IN ('PENDING', 'UNKNOWN')) AS payment_open
			  FROM seats s
			 WHERE s.show_id = :showId AND s.seat_id = :seatId""";

	/** The free seats now, best first: the bots' snapshot (6.5), up to a second old when they read it. */
	static final String FREE_SEATS = """
			SELECT seat_id FROM seats
			 WHERE show_id = :showId
			   AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now))
			 ORDER BY best_rank""";

	/**
	 * At the end of a show (6.1, M4): frees the seats still held, except those whose hold has a payment
	 * the bank may still charge ({@code PENDING} or {@code UNKNOWN}), which are left to that payment:
	 * a charge can still buy its seat, or it is refunded. A many-row update like the sweep, so it skips
	 * seats another transaction has locked ({@code SKIP LOCKED}) instead of waiting for them while it
	 * keeps the seats it has taken (6.3); the caller repeats it until nothing is left.
	 */
	static final String RELEASE_OPEN_HOLDS = """
			UPDATE seats
			   SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL
			 WHERE show_id = :showId
			   AND seat_id = ANY (ARRAY(SELECT s.seat_id FROM seats s
			                             WHERE s.show_id = :showId AND s.status = 'HELD'
			                               AND NOT EXISTS (SELECT 1 FROM payments p
			                                                WHERE p.show_id = s.show_id AND p.hold_id = s.hold_id
			                                                  AND p.status IN ('PENDING', 'UNKNOWN'))
			                             FOR UPDATE OF s SKIP LOCKED))
			   AND status = 'HELD'
			RETURNING seat_id""";

	/** The seats still held whose hold has no open payment: what {@link #RELEASE_OPEN_HOLDS} has left. */
	static final String OPEN_HOLDS_LEFT = """
			SELECT count(*) FROM seats s
			 WHERE s.show_id = :showId AND s.status = 'HELD'
			   AND NOT EXISTS (SELECT 1 FROM payments p
			                    WHERE p.show_id = s.show_id AND p.hold_id = s.hold_id AND p.status IN ('PENDING', 'UNKNOWN'))""";

	/** The index that keeps one held seat per buyer (V2). */
	static final String ONE_HOLD_PER_BUYER = "seats_one_hold_per_buyer";

	private static final char[] TICKET_CODE_CHARACTERS = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray();

	private static final Logger logger = LoggerFactory.getLogger(SeatService.class);

	private final JdbcClient jdbc;

	private final TransactionTemplate transactions;

	private final OpenShows openShows;

	@Autowired
	public SeatService(JdbcClient jdbc, TransactionTemplate transactions, OpenShows openShows) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.openShows = openShows;
	}

	/**
	 * A seat service on another pool or schema, as some tests make: the shows it opens go into a
	 * registry of its own, which nothing else reads.
	 */
	SeatService(JdbcClient jdbc, TransactionTemplate transactions) {
		this(jdbc, transactions, new OpenShows());
	}

	/**
	 * Inserts the seats of a new show, all free, with their ranks, and returns what the engine keeps
	 * about them in memory, which it also adds to {@link OpenShows}. The show and its buyers are
	 * inserted with {@code ShowStore}.
	 */
	public ShowSeats open(UUID showId, Hall hall, ShowClock clock, SeatSettings settings) {
		int[] ranks = hall.bestRanks();
		JdbcClient.BatchSpec batch = this.jdbc.sql(CREATE_SEAT).batch();
		for (int seat = 1; seat <= hall.seatCount(); seat++) {
			int seatId = seat;
			batch = batch.entry((entry) -> entry.param("showId", showId)
				.param("seatId", seatId)
				.param("bestRank", ranks[seatId]));
		}
		batch.update();
		ShowSeats show = new ShowSeats(showId, hall, clock, settings);
		this.openShows.add(show);
		return show;
	}

	/** {@link #hold(ShowSeats, UUID, int, boolean, long)}, the attempt starting now. */
	public HoldOutcome hold(ShowSeats show, UUID buyerId, int seatId, boolean fallback) {
		return hold(show, buyerId, seatId, fallback, System.nanoTime());
	}

	/**
	 * Holds a seat for the buyer for one hold length of show time (6.3). A buyer holds one seat at a
	 * time, and none once they have a ticket: both answer {@link HoldOutcome.AlreadyHolding}.
	 *
	 * <p>The ticket is looked for in the hold's own transaction, after the update that took the seat
	 * (added after M4's second review: the one-hold-per-buyer index covers held seats only, so once a
	 * callback or the reconciler had sold the buyer's held seat, a buyer with a ticket was given a
	 * second seat). The update has waited in {@code seats_one_hold_per_buyer} for any transaction that
	 * was changing the buyer's held seat, a sale included, and a seat still held for the buyer fails it;
	 * so by the time the look runs (a new statement, which under Read Committed reads every commit made
	 * before it starts), every ticket the buyer can get from an earlier hold is committed and seen. A
	 * look before the update could miss a sale that commits between the two.
	 * @param fallback whether to hold the best free seat left if this one is taken (the suggested
	 * seat's button sends it; a seat picked on the map is held exactly as picked)
	 * @param startedAtNanos {@link System#nanoTime()} when the buyer made the attempt, for the race
	 * and taken-seat classification
	 * @throws IllegalArgumentException if the hall has no such seat
	 */
	public HoldOutcome hold(ShowSeats show, UUID buyerId, int seatId, boolean fallback, long startedAtNanos) {
		requireNoTransaction("hold");
		if (!show.hall().contains(seatId)) {
			throw new IllegalArgumentException("No seat " + seatId + " in a hall of " + show.hall().seatCount());
		}
		long now = show.clock().nowMs();
		freeOwnExpiredHold(show, buyerId, now);
		SeatRow before = readSeat(show, seatId);
		UUID holdId = UUID.randomUUID();
		long heldUntilMs = now + show.settings().holdMs();
		int extensionsLeft = show.settings().maxExtensions();
		try {
			Attempt attempt = holdSeat(show, buyerId, seatId, holdId, now);
			if (attempt.buyerHasTicket()) {
				return new HoldOutcome.AlreadyHolding();
			}
			if (attempt.held()) {
				return new HoldOutcome.Held(holdId, seatId, heldUntilMs, extensionsLeft, false);
			}
		}
		catch (DuplicateKeyException ex) {
			return alreadyHolding(ex);
		}
		if (holdsOrHasTicket(show, buyerId)) {
			return new HoldOutcome.AlreadyHolding();
		}
		LostAttempt lost = classify(show, seatId, before, startedAtNanos, now);
		if (fallback) {
			try {
				Attempt attempt = holdNextBest(show, buyerId, holdId, now);
				if (attempt.buyerHasTicket()) {
					return new HoldOutcome.AlreadyHolding();
				}
				if (attempt.held()) {
					int heldSeat = attempt.heldSeat();
					return new HoldOutcome.Held(holdId, heldSeat, heldUntilMs, extensionsLeft, heldSeat != seatId);
				}
			}
			catch (DuplicateKeyException ex) {
				return alreadyHolding(ex);
			}
		}
		OptionalInt nextBest = bestFreeSeat(show, now);
		return nextBest.isPresent() ? new HoldOutcome.SeatTaken(nextBest.getAsInt(), lost) : new HoldOutcome.SoldOut(lost);
	}

	/** Adds one hold length to the buyer's hold, if it has time left and extensions left (D19). */
	public ExtendOutcome extend(ShowSeats show, UUID buyerId, UUID holdId) {
		requireNoTransaction("extend");
		long now = show.clock().nowMs();
		int maxExtensions = show.settings().maxExtensions();
		Optional<long[]> extended = this.jdbc.sql(EXTEND)
			.param("showId", show.showId())
			.param("holdId", holdId)
			.param("buyerId", buyerId)
			.param("now", now)
			.param("holdMs", show.settings().holdMs())
			.param("maxExtensions", maxExtensions)
			.query((rs, row) -> new long[] { rs.getLong("held_until_ms"), rs.getInt("hold_extensions") })
			.optional();
		if (extended.isPresent()) {
			return new ExtendOutcome.Extended(extended.get()[0], maxExtensions - (int) extended.get()[1]);
		}
		Optional<long[]> hold = this.jdbc.sql(READ_HOLD)
			.param("showId", show.showId())
			.param("holdId", holdId)
			.param("buyerId", buyerId)
			.query((rs, row) -> new long[] { rs.getLong("held_until_ms"), rs.getInt("hold_extensions") })
			.optional();
		if (hold.isPresent() && hold.get()[0] > now && hold.get()[1] >= maxExtensions) {
			return new ExtendOutcome.NoExtensionsLeft();
		}
		return new ExtendOutcome.HoldExpired();
	}

	/**
	 * Pushes the end of the buyer's hold {@code shiftMs} ahead, if the hold still has time left
	 * ({@link #PUSH_HOLD}): the visitor's pause while their page is hidden (6.1, M5). One statement.
	 * @return the hold's new end, in show time, or empty if the buyer has no such hold with time left
	 */
	public OptionalLong pushHold(ShowSeats show, UUID buyerId, UUID holdId, long shiftMs) {
		requireNoTransaction("pushHold");
		return this.jdbc.sql(PUSH_HOLD)
			.param("shiftMs", shiftMs)
			.param("showId", show.showId())
			.param("holdId", holdId)
			.param("buyerId", buyerId)
			.param("now", show.clock().nowMs())
			.query(Long.class)
			.optional()
			.map(OptionalLong::of)
			.orElse(OptionalLong.empty());
	}

	/**
	 * Pulls the end of the buyer's hold {@code shiftMs} back ({@link #PULL_HOLD}): the part of a push
	 * that the pause did not use. One statement.
	 * @return the hold's new end, in show time, or empty if the buyer no longer holds it
	 */
	public OptionalLong pullHold(ShowSeats show, UUID buyerId, UUID holdId, long shiftMs) {
		requireNoTransaction("pullHold");
		return this.jdbc.sql(PULL_HOLD)
			.param("shiftMs", shiftMs)
			.param("showId", show.showId())
			.param("holdId", holdId)
			.param("buyerId", buyerId)
			.query(Long.class)
			.optional()
			.map(OptionalLong::of)
			.orElse(OptionalLong.empty());
	}

	/**
	 * Frees the buyer's held seat, unless the hold has a payment {@code PENDING} or {@code UNKNOWN}
	 * (6.3). It locks the seat first and only then looks for a payment, in a statement of its own:
	 * under Read Committed each statement reads the newest commits, so it sees a payment recorded
	 * while it waited for the lock. Looked for in the release's own {@code WHERE}, the payment would
	 * be read from the statement's snapshot, taken before that wait, and missed.
	 */
	public ReleaseOutcome release(ShowSeats show, UUID buyerId, UUID holdId) {
		requireNoTransaction("release");
		long now = show.clock().nowMs();
		return inTransaction(() -> {
			Optional<Integer> held = this.jdbc.sql(LOCK_HELD_SEAT)
				.param("showId", show.showId())
				.param("holdId", holdId)
				.param("buyerId", buyerId)
				.query(Integer.class)
				.optional();
			if (held.isEmpty()) {
				return new ReleaseOutcome.HoldExpired();
			}
			boolean paying = Boolean.TRUE.equals(this.jdbc.sql(PAYMENT_IN_PROGRESS)
				.param("showId", show.showId())
				.param("holdId", holdId)
				.query(Boolean.class)
				.single());
			if (paying) {
				return new ReleaseOutcome.PaymentInProgress();
			}
			int seatId = this.jdbc.sql(RELEASE)
				.param("showId", show.showId())
				.param("holdId", holdId)
				.param("buyerId", buyerId)
				.query(Integer.class)
				.single();
			changeBeforeCommit(show, now, List.of(seatId), SeatState.FREE);
			return new ReleaseOutcome.Released(seatId);
		});
	}

	/**
	 * Frees this show's holds that have run out, and puts the changes into this show's stream
	 * (6.3). {@link SeatSweeper} calls it every second of show time. It leaves a seat that another
	 * transaction has locked to the next sweep, rather than wait for it.
	 * @return the seats it freed, in seat order (as they go into the stream)
	 */
	public List<Integer> sweep(ShowSeats show) {
		requireNoTransaction("sweep");
		long now = show.clock().nowMs();
		return inTransaction(() -> {
			// RETURNING follows the scan, in no fixed order.
			List<Integer> freed = this.jdbc.sql(SWEEP)
				.param("showId", show.showId())
				.param("now", now)
				.query(Integer.class)
				.list()
				.stream()
				.sorted()
				.toList();
			changeBeforeCommit(show, now, freed, SeatState.FREE);
			return freed;
		});
	}

	/**
	 * The sale step of {@code settle()} (6.4, step 3): sells the held seat and issues the ticket. It
	 * joins the caller's transaction if there is one (settle's, from M3), and runs its own if not.
	 * @return {@link Sale.Sold} with the ticket, or {@link Sale.HoldGone} if nothing could be sold
	 * @throws TicketRefusedException if a unique constraint of {@code tickets} refused the ticket; the
	 * transaction then rolls back. A refusal because the seat already has a ticket means layer 1
	 * failed: it is counted as {@code secondTicketsRefused} and logged in one line.
	 */
	public Sale sell(ShowSeats show, UUID holdId, int seatId, UUID buyerId, UUID paymentId) {
		long now = show.clock().nowMs();
		String ticketId = ticketCode(show.hall(), seatId);
		try {
			return inTransaction(() -> {
				int sold = this.jdbc.sql(SELL)
					.param("buyerId", buyerId)
					.param("showId", show.showId())
					.param("seatId", seatId)
					.param("holdId", holdId)
					.update();
				if (sold == 0) {
					return new Sale.HoldGone();
				}
				this.jdbc.sql(ISSUE_TICKET)
					.param("showId", show.showId())
					.param("seatId", seatId)
					.param("ticketId", ticketId)
					.param("buyerId", buyerId)
					.param("paymentId", paymentId)
					.param("issuedAtMs", now)
					.update();
				changeBeforeCommit(show, now, List.of(seatId), SeatState.SOLD);
				return new Sale.Sold(new Ticket(ticketId, show.showId(), seatId, buyerId, paymentId, now));
			});
		}
		catch (DuplicateKeyException ex) {
			TicketRefusedException.Reason reason = refusalReason(ex);
			if (reason == null) {
				throw ex;
			}
			if (reason == TicketRefusedException.Reason.SEAT_HAS_TICKET) {
				show.countSecondTicketRefused();
				logger.warn("Show {}: the database refused a second ticket for seat {}; the sale rolled back",
						show.showId(), seatId);
			}
			throw new TicketRefusedException(reason, ex);
		}
	}

	/** The best free seat now: free, or held with the hold run out. The suggested seat (6.3). */
	public OptionalInt bestFreeSeat(ShowSeats show) {
		return bestFreeSeat(show, show.clock().nowMs());
	}

	/** The show's seats counted at {@code nowMs} of its show time: free (a run-out hold counts), held, sold. */
	public SeatCounts counts(ShowSeats show, long nowMs) {
		return this.jdbc.sql(COUNTS)
			.param("showId", show.showId())
			.param("now", nowMs)
			.query((rs, row) -> new SeatCounts(rs.getInt("free"), rs.getInt("held"), rs.getInt("sold")))
			.single();
	}

	/**
	 * The hold on this seat as the database has it now: sold with it, still held with a payment open,
	 * still held without one, or gone (see {@link HoldStanding}). It reads; it changes nothing.
	 */
	public HoldStanding holdStanding(ShowSeats show, int seatId, UUID holdId) {
		return this.jdbc.sql(HOLD_STANDING)
			.param("showId", show.showId())
			.param("seatId", seatId)
			.param("holdId", holdId)
			.query((rs, row) -> {
				if (!rs.getBoolean("this_hold")) {
					return HoldStanding.GONE;
				}
				return switch (SeatState.valueOf(rs.getString("status"))) {
					case SOLD -> HoldStanding.SOLD;
					case HELD -> rs.getBoolean("payment_open") ? HoldStanding.PAYING : HoldStanding.HELD;
					case FREE -> HoldStanding.GONE;
				};
			})
			.optional()
			.orElse(HoldStanding.GONE);
	}

	/** The free seats at {@code nowMs} (a run-out hold counts), best first. */
	public int[] freeSeats(ShowSeats show, long nowMs) {
		return this.jdbc.sql(FREE_SEATS)
			.param("showId", show.showId())
			.param("now", nowMs)
			.query(Integer.class)
			.list()
			.stream()
			.mapToInt(Integer::intValue)
			.toArray();
	}

	/**
	 * At the end of a show, once no hold can start (its bots have stopped and the visitor's requests
	 * are refused) and its sweeper is closed: frees the seats still held whose hold has no open
	 * payment, and puts the changes into the show's stream. It skips seats another transaction has
	 * locked and repeats, a short pause apart, until none is left or {@code rounds} are used.
	 * @return the seats it freed, in seat order
	 */
	public List<Integer> releaseOpenHolds(ShowSeats show, int rounds) {
		requireNoTransaction("releaseOpenHolds");
		List<Integer> released = new java.util.ArrayList<>();
		for (int round = 0; round < rounds; round++) {
			long now = show.clock().nowMs();
			released.addAll(inTransaction(() -> {
				List<Integer> freed = this.jdbc.sql(RELEASE_OPEN_HOLDS)
					.param("showId", show.showId())
					.query(Integer.class)
					.list()
					.stream()
					.sorted()
					.toList();
				changeBeforeCommit(show, now, freed, SeatState.FREE);
				return freed;
			}));
			long left = Objects.requireNonNull(
					this.jdbc.sql(OPEN_HOLDS_LEFT).param("showId", show.showId()).query(Long.class).single());
			if (left == 0) {
				break;
			}
			try {
				Thread.sleep(20);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		return released.stream().sorted().toList();
	}

	private void freeOwnExpiredHold(ShowSeats show, UUID buyerId, long now) {
		inTransaction(() -> {
			List<Integer> freed = this.jdbc.sql(FREE_OWN_EXPIRED_HOLD)
				.param("showId", show.showId())
				.param("buyerId", buyerId)
				.param("now", now)
				.query(Integer.class)
				.list();
			changeBeforeCommit(show, now, freed, SeatState.FREE);
			return freed;
		});
	}

	private SeatRow readSeat(ShowSeats show, int seatId) {
		return this.jdbc.sql(READ_SEAT)
			.param("showId", show.showId())
			.param("seatId", seatId)
			.query(SeatService::seatRow)
			.single();
	}

	private Attempt holdSeat(ShowSeats show, UUID buyerId, int seatId, UUID holdId, long now) {
		return inTransaction((status) -> {
			int held = this.jdbc.sql(HOLD)
				.param("holdId", holdId)
				.param("buyerId", buyerId)
				.param("now", now)
				.param("holdMs", show.settings().holdMs())
				.param("showId", show.showId())
				.param("seatId", seatId)
				.update();
			return (held == 1) ? keepUnlessTicket(status, show, buyerId, seatId, holdId, now) : Attempt.NONE;
		});
	}

	private Attempt holdNextBest(ShowSeats show, UUID buyerId, UUID holdId, long now) {
		return inTransaction((status) -> {
			Optional<Integer> held = this.jdbc.sql(HOLD_NEXT_BEST)
				.param("holdId", holdId)
				.param("buyerId", buyerId)
				.param("now", now)
				.param("holdMs", show.settings().holdMs())
				.param("showId", show.showId())
				.query(Integer.class)
				.optional();
			return held.isPresent() ? keepUnlessTicket(status, show, buyerId, held.get(), holdId, now) : Attempt.NONE;
		});
	}

	/**
	 * A hold's update has taken the seat, in the transaction of {@code status}: the hold stays, unless
	 * the buyer has a ticket, which rolls it back (see {@link #hold} for why the look comes after the
	 * update).
	 */
	private Attempt keepUnlessTicket(TransactionStatus status, ShowSeats show, UUID buyerId, int seatId, UUID holdId,
			long now) {
		boolean hasTicket = Boolean.TRUE.equals(this.jdbc.sql(HAS_TICKET)
			.param("showId", show.showId())
			.param("buyerId", buyerId)
			.query(Boolean.class)
			.single());
		if (hasTicket) {
			status.setRollbackOnly();
			return Attempt.BUYER_HAS_TICKET;
		}
		holdBeforeCommit(show, now, seatId, holdId);
		return new Attempt(seatId, false);
	}

	private boolean holdsOrHasTicket(ShowSeats show, UUID buyerId) {
		return Boolean.TRUE.equals(this.jdbc.sql(HOLDS_OR_HAS_TICKET)
			.param("showId", show.showId())
			.param("buyerId", buyerId)
			.query(Boolean.class)
			.single());
	}

	private OptionalInt bestFreeSeat(ShowSeats show, long now) {
		Optional<Integer> seat = this.jdbc.sql(BEST_FREE_SEAT)
			.param("showId", show.showId())
			.param("now", now)
			.query(Integer.class)
			.optional();
		return seat.isPresent() ? OptionalInt.of(seat.get()) : OptionalInt.empty();
	}

	/**
	 * Classifies a failed attempt (6.3, {@link LostAttempt}) and counts it. Never called for a buyer
	 * who already holds a seat.
	 */
	private static LostAttempt classify(ShowSeats show, int seatId, SeatRow before, long startedAtNanos, long now) {
		boolean race;
		if (before.freeAt(now)) {
			// Free when read, taken by the update: another hold or sale committed in between.
			race = true;
		}
		else {
			ShowSeats.CommittedHold hold = show.lastHold(seatId);
			race = hold != null && hold.holdId().equals(before.holdId()) && hold.atNanos() - startedAtNanos > 0;
		}
		if (race) {
			show.countRace();
		}
		else {
			show.countTriedTakenSeat();
		}
		return new LostAttempt(race, before.status(), before.heldBy());
	}

	private HoldOutcome alreadyHolding(DuplicateKeyException ex) {
		if (!ONE_HOLD_PER_BUYER.equals(violatedConstraint(ex))) {
			throw ex;
		}
		return new HoldOutcome.AlreadyHolding();
	}

	/** Runs {@code work} in a transaction: its own, or the caller's if there is one. */
	private <T> T inTransaction(Supplier<T> work) {
		return Objects.requireNonNull(this.transactions.execute((status) -> work.get()));
	}

	/** {@link #inTransaction(Supplier)}, for work that may mark the transaction rollback-only. */
	private <T> T inTransaction(TransactionCallback<T> work) {
		return Objects.requireNonNull(this.transactions.execute(work));
	}

	private static void holdBeforeCommit(ShowSeats show, long now, int seatId, UUID holdId) {
		beforeCommit(() -> {
			show.recordHold(seatId, holdId, System.nanoTime());
			show.changes().add(now, seatId, SeatState.HELD);
		});
	}

	private static void changeBeforeCommit(ShowSeats show, long now, List<Integer> seats, SeatState state) {
		if (!seats.isEmpty()) {
			beforeCommit(() -> seats.forEach((seatId) -> show.changes().add(now, seatId, state)));
		}
	}

	/**
	 * Runs {@code action} just before the current transaction commits, and not at all if it rolls
	 * back. The transaction still holds its row locks then.
	 */
	private static void beforeCommit(Runnable action) {
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {

			@Override
			public void beforeCommit(boolean readOnly) {
				action.run();
			}

		});
	}

	private static void requireNoTransaction(String operation) {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException(
					operation + " runs its own short transactions, so it must not be called inside a transaction");
		}
	}

	private static TicketRefusedException.@Nullable Reason refusalReason(DuplicateKeyException ex) {
		String constraint = violatedConstraint(ex);
		for (TicketRefusedException.Reason reason : TicketRefusedException.Reason.values()) {
			if (reason.constraint().equals(constraint)) {
				return reason;
			}
		}
		return null;
	}

	/** The name of the constraint PostgreSQL reported, from the driver's exception. */
	static @Nullable String violatedConstraint(DataAccessException ex) {
		for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
			if (cause instanceof PSQLException psql) {
				ServerErrorMessage message = psql.getServerErrorMessage();
				return (message != null) ? message.getConstraint() : null;
			}
		}
		return null;
	}

	/** Three random characters and the seat, such as {@code 7Q4-F12}. No 0, 1, I or O. */
	static String ticketCode(Hall hall, int seatId) {
		ThreadLocalRandom random = ThreadLocalRandom.current();
		StringBuilder code = new StringBuilder(8);
		for (int i = 0; i < 3; i++) {
			code.append(TICKET_CODE_CHARACTERS[random.nextInt(TICKET_CODE_CHARACTERS.length)]);
		}
		return code.append('-').append(hall.label(seatId)).toString();
	}

	private static SeatRow seatRow(ResultSet rs, int row) throws SQLException {
		long heldUntilMs = rs.getLong("held_until_ms");
		// Only a free seat has no end time, and freeAt() does not read it for a free seat.
		boolean noEnd = rs.wasNull();
		return new SeatRow(SeatState.valueOf(rs.getString("status")), rs.getObject("hold_id", UUID.class),
				rs.getObject("held_by", UUID.class), noEnd ? Long.MIN_VALUE : heldUntilMs);
	}

	/**
	 * What one hold statement did, in its own transaction: took a seat and committed ({@code heldSeat}),
	 * took none, or took one for a buyer who has a ticket and rolled back.
	 */
	private record Attempt(int heldSeat, boolean buyerHasTicket) {

		static final Attempt NONE = new Attempt(0, false);

		static final Attempt BUYER_HAS_TICKET = new Attempt(0, true);

		boolean held() {
			return this.heldSeat > 0;
		}

	}

	/** A seat as read before a hold attempt. */
	private record SeatRow(SeatState status, @Nullable UUID holdId, @Nullable UUID heldBy, long heldUntilMs) {

		/** Free, or held with the hold run out: what the hold statement would take at {@code now}. */
		boolean freeAt(long now) {
			return this.status == SeatState.FREE || (this.status == SeatState.HELD && this.heldUntilMs <= now);
		}

	}

}
