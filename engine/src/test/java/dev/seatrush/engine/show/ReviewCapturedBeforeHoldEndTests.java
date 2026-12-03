package dev.seatrush.engine.show;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.payments.PaymentReconciler;
import dev.seatrush.engine.seats.HoldOutcome;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of M4. A visitor whose payment answered {@code 202} is {@code paying}; the conductor asks how
 * that payment stands once a second of show time ({@code checkVisitorPayment}), because "on the
 * callback and reconciler paths [the outcome] reaches the visitor through the next poll of /state"
 * (ARCHITECTURE.md 6.4). But in each look, the conductor first sends a visitor whose hold's time is
 * up back to choosing with a new turn, and only then looks at the payment, which by then it no longer
 * knows (the new turn clears {@code paymentId}). So a payment that a callback or the reconciler
 * captured less than a second before the hold's end (after the conductor's last look at it) is never
 * seen: the visitor, who has a ticket, is told to choose a seat again.
 *
 * <p>On a wall clock moved by hand, in steps of 50 ms as real time would: the visitor holds the first
 * of two seats until 3,500 ms of show time, pays (the staged timeout: {@code 202}); the conductor looks
 * at the payment at about 550, 1,550 and 2,550 ms; at 2,600 ms the reconciler, at its due time,
 * captures it (the seat is sold, the ticket written); show time moves on to 3,600 ms.
 */
@ShowTest
class ReviewCapturedBeforeHoldEndTests {

	static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 2L), Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("timers.holdMs", 3_000L),
			Map.entry("bots.count", 0L), Map.entry("bots.waitingAtDoors", 0L)));

	@Autowired
	private ShowService shows;

	@Autowired
	private PaymentReconciler reconciler;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aPaymentCapturedJustBeforeTheHoldEndsReachesTheVisitor() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = this.shows.create(5, SETTINGS, wall);
		BuyerView paying;
		BuyerView after;
		String paymentStatus;
		Long tickets;
		String storedOutcome = null;
		try {
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			await(show, (view) -> view.phase().equals("turn"));
			HoldOutcome hold = show.hold(1, false);
			assertThat(hold).isInstanceOf(HoldOutcome.Held.class);
			HoldOutcome.Held held = (HoldOutcome.Held) hold;
			assertThat(held.heldUntilMs()).isEqualTo(3_500);
			PaymentAnswer first = show.pay(UUID.randomUUID().toString(), held.holdId(), SETTINGS.priceCoins());
			assertThat(first.status()).isEqualTo(202);
			paying = show.view(show.visitorId());
			assertThat(paying.phase()).isEqualTo("paying");
			UUID paymentId = Objects.requireNonNull(paying.paymentId());

			stepTo(wall, show, 2_600);
			// The conductor's last look at the payment (once a second of show time) was at 2,550 ms or later.
			long lastLook = awaitLastLookAtPayment(show, 2_550);
			// The reconciler finds the bank's charge at its due time, and settles it: the seat is sold.
			this.jdbc.sql("UPDATE payments SET next_check_at = 0 WHERE id = :id").param("id", paymentId).update();
			System.out.println("review, captured before the hold's end: reconciler " + this.reconciler.reconcileOnce());
			paymentStatus = this.jdbc.sql("SELECT status FROM payments WHERE id = :id")
				.param("id", paymentId)
				.query(String.class)
				.single();
			tickets = this.jdbc.sql("SELECT count(*) FROM tickets WHERE show_id = :showId AND buyer_id = :buyerId")
				.param("showId", show.id())
				.param("buyerId", show.visitorId())
				.query(Long.class)
				.single();

			stepTo(wall, show, 3_600);
			after = await(show, (view) -> !view.phase().equals("paying"));
			System.out.println("review, captured before the hold's end: the conductor's last look at the payment at "
					+ lastLook + " ms; payment " + paymentStatus + " at 2,600 ms, the "
					+ "visitor's tickets " + tickets + "; at " + after.showTimeMs() + " ms the visitor's view: phase "
					+ after.phase() + ", outcome " + after.outcome() + ", payment " + after.paymentId() + ", turn ends at "
					+ after.turnEndsAtMs());
		}
		finally {
			// Ends the show: the visitor's turn (if any) and the bots' 3:00 run out.
			wall.advanceMs(200_000);
			try {
				System.out.println("review, captured before the hold's end: result "
						+ show.result().get(60, TimeUnit.SECONDS).json());
				storedOutcome = this.jdbc.sql("SELECT outcome FROM buyers WHERE show_id = :showId AND id = :id")
					.param("showId", show.id())
					.param("id", show.visitorId())
					.query(String.class)
					.single();
				System.out.println("review, captured before the hold's end: the visitor's outcome in memory "
						+ show.view(show.visitorId()).outcome() + ", in buyers " + storedOutcome);
			}
			catch (Exception ex) {
				System.out.println("review, captured before the hold's end: the show did not end cleanly: " + ex);
			}
		}
		assertThat(paymentStatus).isEqualTo("CAPTURED");
		assertThat(tickets).isEqualTo(1);
		// The visitor bought the seat before the hold's time was up: done, with a ticket, not back to choosing.
		assertThat(after.phase()).isEqualTo("done");
		assertThat(after.outcome()).isEqualTo("ticket");
	}

	/** Moves show time on in steps of 50 ms, giving the conductor a moment after each, as real time would. */
	private static void stepTo(ManualWallClock wall, LiveShow show, long showTimeMs) throws InterruptedException {
		while (show.clock().nowMs() < showTimeMs) {
			wall.advanceMs(Math.min(50, showTimeMs - show.clock().nowMs()));
			Thread.sleep(30);
		}
	}

	/**
	 * Waits until the conductor's last look at the visitor's payment ({@code LiveShow.visitorPaymentAtMs},
	 * read by reflection under the show's own lock) is at {@code showTimeMs} or later.
	 */
	private static long awaitLastLookAtPayment(LiveShow show, long showTimeMs) throws Exception {
		Field lockField = LiveShow.class.getDeclaredField("lock");
		lockField.setAccessible(true);
		ReentrantLock lock = (ReentrantLock) lockField.get(show);
		Field lookField = LiveShow.class.getDeclaredField("visitorPaymentAtMs");
		lookField.setAccessible(true);
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (true) {
			long look;
			lock.lock();
			try {
				look = lookField.getLong(show);
			}
			finally {
				lock.unlock();
			}
			if (look >= showTimeMs) {
				return look;
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("The conductor's last look at the payment stayed at " + look + " ms");
			}
			Thread.sleep(10);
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

}
