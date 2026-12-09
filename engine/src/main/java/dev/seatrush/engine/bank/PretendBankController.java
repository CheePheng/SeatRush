package dev.seatrush.engine.bank;

import java.util.List;
import java.util.UUID;

import dev.seatrush.engine.bank.PretendBank.Charge;
import dev.seatrush.engine.bank.PretendBank.ChargeOutcome;
import dev.seatrush.engine.bank.PretendBank.ChargeRequest;
import dev.seatrush.engine.bank.PretendBank.RefundResult;
import org.jspecify.annotations.Nullable;

import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Pretend Bank's routes, {@code /bank/**}. They are served on the loopback port only (D37): the
 * engine's port filter answers {@code 404} for them anywhere else.
 *
 * <p>The answers behind {@code ResponseEntity<?>} are registered for JSON binding in the native
 * image: Spring's AOT step cannot see them (ARCHITECTURE.md Section 14).
 */
@RestController
@RequestMapping("/bank")
@RegisterReflectionForBinding({ PretendBankController.ChargeAnswer.class, PretendBankController.RefundAnswer.class,
		PretendBankController.BankProblem.class })
class PretendBankController {

	/** The staging header (6.4, said on the page): {@value #ANSWER_LATE} is the only scenario. */
	static final String SCENARIO_HEADER = "X-Pretend-Bank-Scenario";

	/** Commit the charge, then answer only after {@link PretendBankSettings#lateAnswer()}. */
	static final String ANSWER_LATE = "answer-late";

	/** The longest payer reference the bank takes (the engine sends a buyer's id). */
	static final int MAX_PAYER_REF = 64;

	/**
	 * A charge or a void, as the bank answers.
	 * @param replayed whether the key already had this row before the request
	 * @param voided whether the row is a void tombstone, which refuses any charge with the key
	 */
	record ChargeAnswer(UUID chargeId, UUID key, String status, @Nullable UUID showId, @Nullable String payerRef,
			@Nullable Integer amountCoins, boolean replayed, boolean voided) {

		static ChargeAnswer of(Charge charge, boolean replayed) {
			return new ChargeAnswer(charge.chargeId(), charge.key(), charge.status(), charge.showId(), charge.payerRef(),
					charge.amountCoins(), replayed, charge.isVoid());
		}

	}

	record RefundAnswer(UUID refundId, UUID chargeId, UUID key, boolean replayed) {
	}

	record PayerCharges(String payerRef, UUID showId, List<ChargeAnswer> charges) {
	}

	record BankProblem(String error) {
	}

	private final PretendBank bank;

	private final PretendBankSettings settings;

	PretendBankController(PretendBank bank, PretendBankSettings settings) {
		this.bank = bank;
		this.settings = settings;
	}

	/**
	 * Charges a key once. {@code 201} for a new charge; {@code 200} for a key that already had a row,
	 * with {@code replayed: true}, and {@code voided: true} if that row is a void.
	 */
	@PostMapping("/charges")
	ResponseEntity<?> charge(@RequestBody ChargeRequest request,
			@RequestHeader(name = SCENARIO_HEADER, required = false) @Nullable String scenario) {
		if (scenario != null && !ANSWER_LATE.equals(scenario)) {
			return problem(HttpStatus.BAD_REQUEST, "unknown_scenario");
		}
		UUID key = request.key();
		UUID showId = request.showId();
		String payerRef = request.payerRef();
		Integer amount = request.amountCoins();
		if (key == null || showId == null || payerRef == null || payerRef.isBlank()
				|| payerRef.length() > MAX_PAYER_REF || amount == null || amount <= 0) {
			return problem(HttpStatus.BAD_REQUEST, "invalid_charge");
		}
		boolean late = scenario != null;
		ChargeOutcome outcome;
		try {
			outcome = this.bank.charge(key, showId, payerRef, amount, late);
		}
		catch (PretendBank.KeyReusedException ex) {
			return problem(HttpStatus.UNPROCESSABLE_CONTENT, "key_reused");
		}
		if (late) {
			// Committed already; only the answer is late.
			pause();
		}
		return ResponseEntity.status(outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
			.body(ChargeAnswer.of(outcome.charge(), outcome.replayed()));
	}

	/** The key's row, or {@code 404}. */
	@GetMapping("/charges/{key}")
	ResponseEntity<?> find(@PathVariable UUID key) {
		return this.bank.find(key)
			.<ResponseEntity<?>>map((charge) -> ResponseEntity.ok(ChargeAnswer.of(charge, false)))
			.orElseGet(() -> problem(HttpStatus.NOT_FOUND, "no_such_charge"));
	}

	/** The payer's charges in a show: what the engine counts as {@code chargeCount}. */
	@GetMapping("/payers/{payerRef}/charges")
	PayerCharges payerCharges(@PathVariable String payerRef, @RequestParam("show") UUID showId) {
		List<ChargeAnswer> charges = this.bank.payerCharges(payerRef, showId)
			.stream()
			.map((charge) -> ChargeAnswer.of(charge, false))
			.toList();
		return new PayerCharges(payerRef, showId, charges);
	}

	/** Refunds the key's charge once: {@code 201}, or {@code 200} with the first refund. */
	@PostMapping("/charges/{key}/refund")
	ResponseEntity<?> refund(@PathVariable UUID key) {
		RefundResult result = this.bank.refund(key);
		PretendBank.Refund refund = result.refund();
		if (refund == null) {
			return (result.refused() == PretendBank.RefundRefused.CHARGE_VOIDED)
					? problem(HttpStatus.CONFLICT, "charge_voided") : problem(HttpStatus.NOT_FOUND, "no_such_charge");
		}
		return ResponseEntity.status(refund.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
			.body(new RefundAnswer(refund.refundId(), refund.chargeId(), refund.key(), refund.replayed()));
	}

	/**
	 * Voids the key: {@code 200} with whichever row the key has now, the new void or the charge that
	 * got there first ({@code replayed: true}).
	 */
	@PostMapping("/charges/{key}/void")
	ChargeAnswer voidKey(@PathVariable UUID key) {
		ChargeOutcome outcome = this.bank.voidKey(key);
		return ChargeAnswer.of(outcome.charge(), outcome.replayed());
	}

	private void pause() {
		try {
			Thread.sleep(this.settings.lateAnswer());
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private static ResponseEntity<?> problem(HttpStatus status, String error) {
		return ResponseEntity.status(status).body(new BankProblem(error));
	}

}
