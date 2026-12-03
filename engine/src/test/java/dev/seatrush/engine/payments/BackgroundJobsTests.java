package dev.seatrush.engine.payments;

import java.time.Duration;
import java.util.UUID;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The two background jobs run on their own once started, as they do in the engine
 * ({@code seatrush.jobs.auto-startup}, on as shipped): Pretend Bank's sender delivers callbacks as
 * they fall due, and the reconciler finishes what nothing else would. The wall clock here moves by
 * hand; the jobs' own loops run on real time.
 */
class BackgroundJobsTests extends PaymentTestSupport {

	@Test
	void theCallbackSenderAndTheReconcilerRunOnTheirOwn() {
		this.outbox.start();
		this.reconciler.start();
		try {
			assertThat(this.outbox.isRunning()).isTrue();
			assertThat(this.reconciler.isRunning()).isTrue();

			// The sender: a staged payment's callback, once due, settles it.
			Scene staged = scene(new Hall(1, 3), 1);
			HoldOutcome.Held held = hold(staged, 0, 2);
			PaymentAnswer unknown = pay(staged, 0, key(), held, true);
			assertThat(unknown.status()).isEqualTo(202);
			UUID stagedPayment = UUID.fromString((String) body(unknown).get("paymentId"));
			this.clock.advance(LATE_CHARGE_CALLBACK);
			until(Duration.ofSeconds(10), () -> payment(stagedPayment).status() == PaymentStatus.CAPTURED);
			assertThat(payment(stagedPayment).settledBy()).isIn(SettledBy.CALLBACK, SettledBy.RECONCILER);

			// The reconciler: a payment the bank never saw is voided and cancelled, which only it does.
			Scene dropped = scene(new Hall(1, 3), 1);
			HoldOutcome.Held other = hold(dropped, 0, 2);
			this.bank.dropNextChargeOf(dropped.buyer(0));
			PaymentAnswer lost = pay(dropped, 0, key(), other, false);
			assertThat(lost.status()).isEqualTo(202);
			UUID lostPayment = UUID.fromString((String) body(lost).get("paymentId"));
			this.clock.advance(Duration.ofSeconds(51));
			until(Duration.ofSeconds(15), () -> payment(lostPayment).status() == PaymentStatus.CANCELLED);
			System.out.println("payments: the jobs on their own: the staged payment settled by "
					+ payment(stagedPayment).settledBy() + ", the lost one cancelled; copies sent "
					+ this.outbox.copiesSent() + ", reconciler runs " + this.reconciler.runs());
		}
		finally {
			this.outbox.stop();
			this.reconciler.stop();
		}
		assertThat(this.outbox.isRunning()).isFalse();
		assertThat(this.reconciler.isRunning()).isFalse();
	}

}
