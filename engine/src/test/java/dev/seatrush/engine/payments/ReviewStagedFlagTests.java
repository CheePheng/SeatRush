package dev.seatrush.engine.payments;

import java.util.Map;
import java.util.UUID;

import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * From the review of M3. A staged first call that fails for a reason the staging did not cause
 * must not be reported as staged. Section 5 says "A real timeout says false", Section 3 says the
 * page says when a timeout was not staged, and Appendix A shows {@code staged: true} as "We caused
 * this timeout on purpose". M3 added {@code reason: bank_error} because "a connection that drops is
 * not a timeout, and the page should not say the bank was slow". The staged scenario (answer late)
 * can only end in a read timeout; a dropped connection, a connect timeout or a 5xx on the staged
 * call is a real failure, so its {@code 202} should say {@code staged: false}.
 */
class ReviewStagedFlagTests extends PaymentTestSupport {

	@Test
	void aStagedFirstCallThatNeverReachedTheBankIsNotReportedAsStaged() {
		Scene scene = scene(new Hall(1, 3), 1);
		HoldOutcome.Held held = hold(scene, 0, 2);
		// The connection drops before the request reaches the bank: no late answer, no timeout.
		this.bank.dropNextChargeOf(scene.buyer(0));
		PaymentAnswer first = pay(scene, 0, key(), held, true);
		System.out.println("review: a staged first call that never reached the bank: " + first);
		assertThat(first.status()).isEqualTo(202);
		Map<String, Object> body = body(first);
		assertThat(body).containsEntry("reason", "bank_error");
		assertThat(bankRow(UUID.fromString((String) body.get("paymentId")))).isEmpty();
		assertThat(body).as("staged, for a failure the staging did not cause").containsEntry("staged", false);
	}

}
