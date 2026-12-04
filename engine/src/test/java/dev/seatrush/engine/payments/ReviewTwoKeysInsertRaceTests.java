package dev.seatrush.engine.payments;

import java.lang.reflect.Constructor;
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
 * From the third review of M3. ARCHITECTURE.md 6.4, as built: "Two requests with different keys
 * racing for one hold: the second insert meets {@code payments_one_live_per_hold} and takes the
 * first's payment". No M3 test reached that branch of {@code PaymentService.open} (the
 * {@code DuplicateKeyException} caught, then the payment adopted in the next round): in a full run
 * PostgreSQL logged no violation of that index. The other two-key tests are sequential (the second
 * key finds the payment with its first look) or end at the second look (the seat already sold).
 *
 * <p>Here the second key is paused after its first look (no payment yet) and before it locks the
 * hold's seat; the first key then records its payment, and its charge is held on its way to the
 * bank, so the seat stays held. Let go, the second key locks the seat, its insert meets the index,
 * and it must take the first key's payment: one payment, one charge, both keys the same answer.
 */
class ReviewTwoKeysInsertRaceTests extends PaymentTestSupport {

	/** A wall clock that holds the thread of the first reading after {@link #arm()} until {@link #release}. */
	static final class Pause implements WallClock {

		final CountDownLatch reached = new CountDownLatch(1);

		final CountDownLatch release = new CountDownLatch(1);

		private final WallClock time;

		private volatile boolean armed;

		Pause(WallClock time) {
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
	void aSecondKeyWhoseInsertMeetsTheIndexTakesTheFirstKeysPayment() throws Exception {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		Pause pause = new Pause(scene.wall());
		ShowSeats sameShowPausable = showSeats(scene.id(), scene.seats().hall(), new ShowClock(pause),
				scene.seats().settings());
		var executor = Executors.newVirtualThreadPerTaskExecutor();

		// The second key: paused after its first look, before it locks the seat.
		pause.arm();
		String secondKey = key();
		CompletableFuture<PaymentAnswer> second = CompletableFuture.supplyAsync(() -> this.payments.pay(sameShowPausable,
				scene.buyer(0), secondKey, new PaymentRequest(held.holdId(), PRICE), false), executor);
		assertThat(pause.reached.await(10, TimeUnit.SECONDS)).isTrue();
		assertThat(paymentsOf(held.holdId())).isEmpty();

		// The first key records its payment; its charge waits on its way to the bank.
		CountDownLatch letCharge = new CountDownLatch(1);
		CountDownLatch charging = this.bank.holdNextChargeOf(scene.buyer(0), letCharge);
		String firstKey = key();
		CompletableFuture<PaymentAnswer> first = CompletableFuture.supplyAsync(() -> pay(scene, 0, firstKey, held, false),
				executor);
		assertThat(charging.await(10, TimeUnit.SECONDS)).isTrue();
		UUID firstPayment = awaitPaymentFor(held.holdId());

		// Let go: the second key locks the seat, still held, and inserts.
		pause.release.countDown();
		PaymentAnswer secondAnswer = second.get(15, TimeUnit.SECONDS);
		letCharge.countDown();
		PaymentAnswer firstAnswer = first.get(15, TimeUnit.SECONDS);
		// The second key's first look found nothing (it was paused after it), so it can only have found
		// the first key's payment through its insert meeting the index (PostgreSQL logs that refusal).
		System.out.println("review: two keys racing for one hold, the second paused before its lock; second: "
				+ secondAnswer + "; first: " + firstAnswer);
		assertThat(secondAnswer.status()).isEqualTo(201);
		assertThat(body(secondAnswer)).containsEntry("paymentId", firstPayment.toString());
		assertThat(firstAnswer.status()).isEqualTo(201);
		assertThat(firstAnswer.body()).isEqualTo(secondAnswer.body());
		assertThat(paymentsOf(held.holdId())).hasSize(1);
		assertThat(this.moneyCheck.check(scene.id())).isEqualTo(new MoneyCheckResult(1, 1, 0, 0, 0, 0));
	}

	private static ShowSeats showSeats(UUID showId, Hall hall, ShowClock clock, SeatSettings settings) throws Exception {
		Constructor<ShowSeats> constructor = ShowSeats.class.getDeclaredConstructor(UUID.class, Hall.class,
				ShowClock.class, SeatSettings.class);
		constructor.setAccessible(true);
		return constructor.newInstance(showId, hall, clock, settings);
	}

}
