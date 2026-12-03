package dev.seatrush.engine.payments;

import java.util.List;
import java.util.UUID;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/**
 * No bank call inside a database transaction (ARCHITECTURE.md 6.4): every call of the bank client
 * checks first, and fails if a transaction is active, before anything reaches the bank. So does
 * every payment step that calls the bank between its own transactions.
 */
class BankCallsOutsideTransactionsTests extends PaymentTestSupport {

	/** The engine's own client, as shipped (the context's primary one is the client with faults). */
	@Autowired
	@Qualifier("bankClient")
	private BankClient plainBank;

	@Autowired
	private ReconcilerBank reconcilerBank;

	@Test
	void aBankCallMadeInsideATransactionFailsTheAssertion() {
		UUID key = UUID.randomUUID();
		UUID payer = UUID.randomUUID();
		UUID show = UUID.randomUUID();
		List<ThrowingCallable> calls = List.of(() -> this.plainBank.charge(key, show, payer, PRICE, false),
				() -> this.plainBank.findCharge(key), () -> this.plainBank.voidCharge(key),
				() -> this.plainBank.refund(key), () -> this.plainBank.payerCharges(payer, show),
				() -> this.reconcilerBank.findCharge(key), () -> this.reconcilerBank.voidCharge(key),
				() -> this.reconcilerBank.refund(key));
		for (ThrowingCallable call : calls) {
			assertThatIllegalStateException().isThrownBy(() -> this.transactions.executeWithoutResult((status) -> {
				try {
					call.call();
				}
				catch (RuntimeException ex) {
					throw ex;
				}
				catch (Throwable ex) {
					throw new IllegalArgumentException(ex);
				}
			})).withMessageContaining("inside a database transaction");
		}
		System.out.println("payments: " + calls.size() + " bank calls inside a transaction each failed the assertion");
		// Nothing reached the bank: not the charge, not the void.
		assertThat(bankRow(key)).isEmpty();
		// Outside a transaction the same call works.
		assertThat(this.plainBank.findCharge(key)).isEmpty();
	}

	@Test
	void thePaymentStepsRefuseToRunInsideATransaction() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		UUID paymentId = UUID.randomUUID();
		BankCharge charge = new BankCharge(UUID.randomUUID(), paymentId, "charged", scene.id(), "x", PRICE, false, false);
		List<ThrowingCallable> steps = List.of(() -> pay(scene, 0, key(), held, false),
				() -> this.payments.settle(paymentId, charge, SettledBy.ANSWER), () -> this.payments.cancel(paymentId));
		for (ThrowingCallable step : steps) {
			assertThatIllegalStateException().isThrownBy(() -> this.transactions.executeWithoutResult((status) -> {
				try {
					step.call();
				}
				catch (RuntimeException ex) {
					throw ex;
				}
				catch (Throwable ex) {
					throw new IllegalArgumentException(ex);
				}
			})).withMessageContaining("must not be called inside a transaction");
		}
		assertThat(paymentsOf(held.holdId())).isEmpty();
	}

}
