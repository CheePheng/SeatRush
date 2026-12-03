package dev.seatrush.engine.show;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import dev.seatrush.engine.payments.BankClient;
import dev.seatrush.engine.payments.IdempotencyStore;
import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.payments.PaymentRequest;
import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.payments.PaymentSettings;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.ShowSeats;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Second review of M4. At a sell-out the bots stop and every buyer choosing is done
 * ({@code sold_out}), the visitor too, unless a request of theirs is running: {@code stopBots} skips
 * busy buyers, and a busy visitor's hold that then answers {@code sold_out} makes them done. But a
 * busy visitor's pay request that then answers {@code hold_expired} (their hold ran out, and the seat
 * went to a bot, whose sale was the last) sends them back to choosing with a new turn, in a show whose
 * every seat is sold and whose bots have stopped. Nothing ends that turn but the visitor's next hold
 * or its own end (2:00 of show time, and the visitor can extend it 10 times), so the show stays open,
 * and keeps its slot, meanwhile (6.1: the show ends once the bots have stopped and the visitor is done).
 *
 * <p>One seat; the visitor first in the queue, one bot second (it thinks 100 ms, and its payment is
 * not staged). The visitor holds the seat until 1,500 ms and asks to pay at 600 ms; that request is
 * held up in the payment service (a stand-in that waits for the test before the real pay request)
 * while show time moves on: the hold runs out, the gate admits the bot, the bot takes the seat and
 * buys it, and the bots stop at the sell-out. Then the visitor's pay request goes on.
 */
@ShowTest
class ReviewTurnAfterSellOutTests {

	static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 1L), Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("timers.holdMs", 1_000L),
			Map.entry("bots.count", 1L), Map.entry("bots.waitingAtDoors", 1L), Map.entry("bots.thinkMinMs", 100L),
			Map.entry("bots.thinkMaxMs", 100L), Map.entry("bots.snapshotEveryMs", 100L),
			Map.entry("bots.stagedPaymentsPer100", 0L)));

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private TransactionTemplate transactions;

	@Autowired
	private SeatService seats;

	@Autowired
	private OpenShows openShows;

	@Autowired
	private IdempotencyStore idempotency;

	@Autowired
	private BankClient bank;

	@Autowired
	private PaymentSettings paymentSettings;

	@Autowired
	private ShowStore store;

	@Autowired
	private ShowCheck check;

	@Autowired
	private JsonMapper json;

	@Autowired
	private Clock clock;

	@Test
	void aVisitorBackToChoosingAfterTheSellOutIsDoneAndTheShowEnds() throws Exception {
		HeldUpPayments payments = new HeldUpPayments(this.jdbc, this.transactions, this.seats, this.openShows,
				this.idempotency, this.bank, this.paymentSettings, this.clock, this.json);
		ShowService shows = new ShowService(this.seats, payments, this.store, this.check, this.openShows, SETTINGS,
				this.json, this.clock);
		ManualWallClock wall = new ManualWallClock();
		try {
			LiveShow show = shows.create(visitorFirst(), SETTINGS, wall);
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			BuyerView turn = await(show, (view) -> view.phase().equals("turn"));
			assertThat(turn.place()).isEqualTo(1);
			HoldOutcome hold = show.hold(1, false);
			assertThat(hold).isInstanceOf(HoldOutcome.Held.class);
			UUID holdId = ((HoldOutcome.Held) hold).holdId();
			stepTo(wall, show, 600);

			// The visitor's pay request, held up before the payment service while show time moves on.
			payments.holdUp(show.visitorId());
			AtomicReference<@Nullable PaymentAnswer> answer = new AtomicReference<>();
			Thread paying = Thread.ofVirtual()
				.start(() -> answer.set(show.pay(UUID.randomUUID().toString(), holdId, SETTINGS.priceCoins())));
			assertThat(payments.entered.await(10, TimeUnit.SECONDS)).isTrue();

			// The hold runs out at 1,500 ms; the bot is admitted, takes the seat, buys it: a sell-out.
			long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
			BuyerView soldOut = show.view(show.visitorId());
			while (!(soldOut.seatsSold() == 1 && soldOut.seatsFree() == 0 && soldOut.seatsHeld() == 0)) {
				if (System.nanoTime() > deadline) {
					throw new AssertionError("The show never sold out: " + soldOut);
				}
				stepTo(wall, show, show.clock().nowMs() + 50);
				soldOut = show.view(show.visitorId());
			}
			Thread.sleep(200);
			payments.letGo();
			paying.join(Duration.ofSeconds(10));
			BuyerView afterAnswer = show.view(show.visitorId());
			// Show time moves on 3 s; the show should end without waiting for the visitor's new turn.
			stepTo(wall, show, show.clock().nowMs() + 3_000);
			boolean ended = awaitDone(show, Duration.ofSeconds(10));
			BuyerView later = show.view(show.visitorId());
			String botOutcome = this.jdbc.sql("""
					SELECT coalesce(t.id, 'none') FROM buyers b LEFT JOIN tickets t ON t.show_id = b.show_id AND t.buyer_id = b.id
					 WHERE b.show_id = :showId AND b.kind = 'BOT'""")
				.param("showId", show.id())
				.query(String.class)
				.single();
			System.out.println("review 2 of M4, turn after the sell-out: sold out at " + soldOut.showTimeMs()
					+ " ms (seats free " + soldOut.seatsFree() + ", held " + soldOut.seatsHeld() + ", sold "
					+ soldOut.seatsSold() + "; the bot's ticket " + botOutcome + "); the visitor's pay request then answered "
					+ answer.get() + "; the visitor at " + afterAnswer.showTimeMs() + " ms: phase " + afterAnswer.phase()
					+ ", turn ends at " + afterAnswer.turnEndsAtMs() + ", turn extensions left "
					+ afterAnswer.turnExtensionsLeft() + "; at " + later.showTimeMs() + " ms: phase " + later.phase()
					+ ", outcome " + later.outcome() + ", the show ended: " + ended);
			assertThat(later.phase()).as("the visitor, back to choosing in a sold-out show whose bots stopped")
				.isEqualTo("done");
			assertThat(later.outcome()).isEqualTo("sold_out");
			assertThat(ended).as("the show ended").isTrue();
		}
		finally {
			payments.letGo();
			shows.destroy();
		}
	}

	private static boolean awaitDone(LiveShow show, Duration within) throws InterruptedException {
		long deadline = System.nanoTime() + within.toNanos();
		while (!show.result().isDone()) {
			if (System.nanoTime() > deadline) {
				return false;
			}
			Thread.sleep(50);
		}
		return true;
	}

	/** A seed whose shuffle puts the visitor first and the bot second (LiveShow's first split stream). */
	private static long visitorFirst() {
		long seed = 1;
		while (new SplittableRandom(seed).split().nextInt(2) != 1) {
			seed++;
		}
		return seed;
	}

	/** Moves show time on in steps of 50 ms, giving the show's threads a moment after each, as real time would. */
	private static void stepTo(ManualWallClock wall, LiveShow show, long showTimeMs) throws InterruptedException {
		while (show.clock().nowMs() < showTimeMs) {
			wall.advanceMs(Math.min(50, showTimeMs - show.clock().nowMs()));
			Thread.sleep(30);
		}
	}

	private static BuyerView await(LiveShow show, Predicate<BuyerView> until) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (true) {
			BuyerView view = show.view(show.visitorId());
			if (until.test(view)) {
				return view;
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("The visitor's view never got there: " + view);
			}
			Thread.sleep(10);
		}
	}

	/** The engine's payment service, whose pay request for one buyer waits for the test before it runs. */
	static final class HeldUpPayments extends PaymentService {

		final CountDownLatch entered = new CountDownLatch(1);

		private final CountDownLatch release = new CountDownLatch(1);

		private volatile @Nullable UUID heldUp;

		HeldUpPayments(JdbcClient jdbc, TransactionTemplate transactions, SeatService seats, OpenShows openShows,
				IdempotencyStore idempotency, BankClient bank, PaymentSettings settings, Clock clock, JsonMapper json) {
			super(jdbc, transactions, seats, openShows, idempotency, bank, settings, clock, json);
		}

		void holdUp(UUID buyerId) {
			this.heldUp = buyerId;
		}

		void letGo() {
			this.release.countDown();
		}

		@Override
		public PaymentAnswer pay(ShowSeats show, UUID buyerId, String idempotencyKey, PaymentRequest request,
				boolean staged) {
			if (buyerId.equals(this.heldUp)) {
				this.entered.countDown();
				try {
					this.release.await(30, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
			}
			return super.pay(show, buyerId, idempotencyKey, request, staged);
		}

	}

}
