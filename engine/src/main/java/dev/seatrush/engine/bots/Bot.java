package dev.seatrush.engine.bots;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.show.BuyerOutcome;
import dev.seatrush.engine.show.ShowActionRefused;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A bot: a simulated buyer running a buyer's script on its own virtual thread (ARCHITECTURE.md
 * Section 8, D16). It waits for its turn, thinks, picks a seat from a snapshot of free seats about
 * a second old, holds it, and pays; a failed hold makes it try the next best seat, at most 3 times in
 * all, then it leaves. A payment that times out is retried with the same key after a pause. It calls
 * the same booking code as the visitor's requests, in-process, through its show ({@link Stage}), and
 * skips the internet path; its payments still reach Pretend Bank over loopback HTTP.
 *
 * <p>Every wait is on the show's clock, and ends early once the show stops its bots: a bot then
 * stops at its next step, never in the middle of a call.
 */
public final class Bot implements Runnable {

	/** What a bot can do in its show. Its show implements it. */
	public interface Stage {

		/**
		 * Waits until the bot is admitted.
		 * @return false if it never will be: the show sold out, or stopped its bots
		 */
		boolean awaitTurn(UUID bot) throws InterruptedException;

		/**
		 * Waits {@code showMs} of show time.
		 * @return false if the show stopped its bots meanwhile
		 */
		boolean pause(long showMs) throws InterruptedException;

		/** Whether the show has stopped its bots. */
		boolean botsStopped();

		/** The free seats, best first, as the show saw them about a second of show time ago (Section 8). */
		int[] freeSeats();

		/** Each seat's rank, 1 for the best, indexed by seat id. */
		int[] ranks();

		/**
		 * Holds a seat for the bot, as the visitor's request would, and counts what a failed attempt
		 * saw.
		 * @return the outcome, or null if the bot may no longer hold a seat (its turn ran out, or the
		 * show stopped its bots)
		 */
		HoldOutcome hold(UUID bot, int seatId);

		/** Pays for the bot's hold, as the visitor's request would. */
		PaymentAnswer pay(UUID bot, String idempotencyKey, UUID holdId, boolean staged);

		/** The bot leaves, with this outcome, unless the show already gave it one. */
		void leave(UUID bot, BuyerOutcome outcome);

	}

	/** A payment that keeps timing out is left to the reconciler after this many retries. */
	static final int MAX_PAYMENT_RETRIES = 5;

	private static final Logger logger = LoggerFactory.getLogger(Bot.class);

	private final UUID id;

	private final BotPlan plan;

	private final int maxAttempts;

	private final Stage stage;

	public Bot(UUID id, BotPlan plan, int maxAttempts, Stage stage) {
		this.id = id;
		this.plan = plan;
		this.maxAttempts = maxAttempts;
		this.stage = stage;
	}

	public UUID id() {
		return this.id;
	}

	@Override
	public void run() {
		try {
			buy();
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
		catch (ShowActionRefused ex) {
			// The show ended between two of the bot's steps.
			this.stage.leave(this.id, BuyerOutcome.STOPPED);
		}
		catch (RuntimeException ex) {
			logger.warn("Bot {} stopped on an error", this.id, ex);
			this.stage.leave(this.id, BuyerOutcome.STOPPED);
		}
	}

	private void buy() throws InterruptedException {
		if (!this.stage.awaitTurn(this.id) || !this.stage.pause(this.plan.thinkMs())) {
			return;
		}
		HoldOutcome.Held held = null;
		Set<Integer> tried = new HashSet<>();
		int lastRank = 0;
		for (int attempt = 0; attempt < this.maxAttempts && held == null; attempt++) {
			if (this.stage.botsStopped()) {
				return;
			}
			int seat = pick(this.stage.freeSeats(), this.stage.ranks(), tried, lastRank, attempt);
			if (seat < 0) {
				// Nothing left in its snapshot.
				this.stage.leave(this.id, BuyerOutcome.SOLD_OUT);
				return;
			}
			HoldOutcome outcome = this.stage.hold(this.id, seat);
			if (outcome == null) {
				return;
			}
			if (outcome instanceof HoldOutcome.Held got) {
				held = got;
			}
			else {
				tried.add(seat);
				lastRank = this.stage.ranks()[seat];
			}
		}
		if (held == null) {
			this.stage.leave(this.id, BuyerOutcome.GAVE_UP);
			return;
		}
		String key = UUID.randomUUID().toString();
		PaymentAnswer answer = this.stage.pay(this.id, key, held.holdId(), this.plan.stagedPayment());
		for (int retry = 0; retry < MAX_PAYMENT_RETRIES && retryable(answer); retry++) {
			if (!this.stage.pause(this.plan.retryAfterMs())) {
				return;
			}
			answer = this.stage.pay(this.id, key, held.holdId(), false);
		}
	}

	/** A {@code 202}, or the same key still being processed: try again with the same key. */
	private static boolean retryable(PaymentAnswer answer) {
		return answer.status() == 202 || (answer.status() == 409 && answer.body().contains("\"request_in_progress\""));
	}

	/**
	 * The seat to try. The first attempt looks into the snapshot at {@code seatChoice} squared, so
	 * the best seats far more often than the worst; a later one takes the next best seat after the
	 * one that failed, or the best one left if none comes after it.
	 * @param freeSeats the snapshot, best first
	 * @return a seat id, or -1 if the snapshot has no seat it has not tried
	 */
	int pick(int[] freeSeats, int[] ranks, Set<Integer> tried, int lastRank, int attempt) {
		int left = 0;
		for (int seat : freeSeats) {
			if (!tried.contains(seat)) {
				left++;
			}
		}
		if (left == 0) {
			return -1;
		}
		if (attempt == 0) {
			int index = (int) (left * this.plan.seatChoice() * this.plan.seatChoice());
			for (int seat : freeSeats) {
				if (!tried.contains(seat) && index-- == 0) {
					return seat;
				}
			}
		}
		int best = -1;
		for (int seat : freeSeats) {
			if (tried.contains(seat)) {
				continue;
			}
			if (best < 0) {
				best = seat;
			}
			if (ranks[seat] > lastRank) {
				return seat;
			}
		}
		return best;
	}

}
