package dev.seatrush.engine.payments;

import java.lang.reflect.Constructor;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.SeatSettings;
import dev.seatrush.engine.seats.ShowSeats;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.WallClock;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * From the second review of M3. Two requests with different keys for one hold (ARCHITECTURE.md 6.4,
 * as built: "the second insert meets payments_one_live_per_hold and takes the first's payment").
 *
 * <p>{@code PaymentService.open} first looks for the hold's live payment ({@code LIVE_FOR_HOLD}, a
 * plain read), and only then locks the hold's seat ({@code LOCK_HOLD}, which requires
 * {@code status = 'HELD'}). If the second request is paused between those two statements while the
 * first request records its payment, gets the bank's answer and sells the seat, the second request's
 * lock finds the seat {@code SOLD}, and it answers, and stores as final, {@code 409 hold_expired}
 * ("Your hold ran out, so the seat went back on sale") for a hold that was just bought, by the same
 * buyer, with the other key. Its earlier read is stale, the same kind of stale read that M3 fixed
 * in the release.
 *
 * <p>The pause is made with a show clock of its own for the second request (the same show, hall and
 * settings, so the same rows): the first thing {@code open} does after its read is take the show
 * time, and this clock holds the thread there. In the engine any pause of that thread between the
 * two statements (scheduling on a quarter of a CPU, a GC pause) does the same, if it lasts longer
 * than the first request's round trip to Pretend Bank.
 */
class ReviewSecondKeyRaceTests extends PaymentTestSupport {

	/** A wall clock that holds the thread of the first call after {@link #arm()} until {@link #release}. */
	static final class StallingWall implements WallClock {

		final CountDownLatch reached = new CountDownLatch(1);

		final CountDownLatch release = new CountDownLatch(1);

		private final WallClock time;

		private volatile boolean armed;

		StallingWall(WallClock time) {
			this.time = time;
		}

		void arm() {
			this.armed = true;
		}

		@Override
		public long nanos() {
			if (this.armed) {
				this.armed = false;
				this.reached.countDown();
				try {
					this.release.await(30, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
			}
			return this.time.nanos();
		}

	}

	@Test
	void aSecondKeyPausedBetweenItsReadAndItsLockDoesNotAnswerHoldExpiredForAHoldTheFirstKeyBought() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		StallingWall stall = new StallingWall(scene.wall());
		ShowSeats sameShowPausable = showSeats(scene.id(), scene.seats().hall(), new ShowClock(stall),
				scene.seats().settings());
		stall.arm();

		var executor = Executors.newVirtualThreadPerTaskExecutor();
		String secondKey = key();
		CompletableFuture<PaymentAnswer> second = CompletableFuture.supplyAsync(() -> this.payments.pay(sameShowPausable,
				scene.buyer(0), secondKey, new PaymentRequest(held.holdId(), PRICE), false), executor);
		// The second request has read that the hold has no live payment, and is about to lock its seat.
		assertThat(stall.reached.await(10, TimeUnit.SECONDS)).isTrue();
		assertThat(paymentsOf(held.holdId())).isEmpty();

		// Meanwhile the first key pays for the hold: an answer in time, the seat sold.
		PaymentAnswer first = pay(scene, 0, key(), held, false);
		assertThat(first.status()).isEqualTo(201);

		stall.release.countDown();
		PaymentAnswer answer = second.get(15, TimeUnit.SECONDS);
		System.out.println("review: the first key: " + first + "; the second key, paused between its read and its lock: "
				+ answer);
		PaymentAnswer replay = this.payments.pay(scene.seats(), scene.buyer(0), secondKey,
				new PaymentRequest(held.holdId(), PRICE), false);
		System.out.println("review: the second key again: " + replay);

		// Money is fine either way: one payment, one charge, one ticket.
		assertThat(paymentsOf(held.holdId())).hasSize(1);
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
		// The second key must answer for the payment the first key made, not say the hold ran out.
		Map<String, Object> body = body(answer);
		assertThat(body.get("code")).as("the second key's answer, stored as final: %s", answer.body())
			.isNotEqualTo("hold_expired");
		assertThat(answer.status()).isEqualTo(201);
		assertThat(body).containsEntry("paymentId", body(first).get("paymentId"));
		assertThat(ticketId(body)).isEqualTo(ticketId(body(first)));
	}

	private static ShowSeats showSeats(UUID showId, Hall hall, ShowClock clock, SeatSettings settings) throws Exception {
		Constructor<ShowSeats> constructor = ShowSeats.class.getDeclaredConstructor(UUID.class, Hall.class,
				ShowClock.class, SeatSettings.class);
		constructor.setAccessible(true);
		return constructor.newInstance(showId, hall, clock, settings);
	}

}
