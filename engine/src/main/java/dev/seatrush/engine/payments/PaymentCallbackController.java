package dev.seatrush.engine.payments;

import java.util.LinkedHashMap;
import java.util.Map;

import dev.seatrush.engine.web.LocalPortFilter;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The engine's route for Pretend Bank's callbacks (ARCHITECTURE.md 6.4, step 6), on the bank's
 * loopback port only (D37). The answer says what became of the payment; the bank only looks at the
 * status: {@code 200} taken, {@code 404} a payment this engine does not run (the bank does not send
 * it again), {@code 400} not an event.
 */
@RestController
class PaymentCallbackController {

	private final PaymentService payments;

	PaymentCallbackController(PaymentService payments) {
		this.payments = payments;
	}

	@PostMapping(LocalPortFilter.CALLBACK_PATH)
	ResponseEntity<Map<String, Object>> receive(@RequestBody BankCallback event) {
		CallbackResult result;
		try {
			result = this.payments.onBankEvent(event);
		}
		catch (IllegalArgumentException ex) {
			return ResponseEntity.badRequest().body(Map.of("error", "not_an_event"));
		}
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("eventId", String.valueOf(event.eventId()));
		body.put("recorded", result.recorded());
		Settlement settlement = result.settlement();
		if (!result.known() || settlement == null) {
			body.put("payment", null);
			return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
		}
		Payment payment = settlement.payment();
		body.put("payment", payment.status().apiName());
		body.put("settledBy", (payment.settledBy() != null) ? payment.settledBy().apiName() : null);
		body.put("ticketId", (settlement instanceof Settlement.Captured captured) ? captured.ticket().id() : null);
		return ResponseEntity.ok(body);
	}

}
