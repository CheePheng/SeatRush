package dev.seatrush.engine.payments;

/**
 * Pretend Bank gave no usable answer: the read timed out, the connection failed, or the bank
 * answered with a server error. The engine cannot tell whether a charge it asked for went through,
 * so the payment becomes {@code UNKNOWN} (6.4).
 */
public final class BankUnavailableException extends RuntimeException {

	private final boolean timedOut;

	BankUnavailableException(String message, boolean timedOut, Throwable cause) {
		super(message, cause);
		this.timedOut = timedOut;
	}

	BankUnavailableException(String message) {
		super(message);
		this.timedOut = false;
	}

	/** Whether the engine's read timed out ({@code bank_timeout}), rather than another failure ({@code bank_error}). */
	public boolean timedOut() {
		return this.timedOut;
	}

	/** The reason in a {@code 202} answer. */
	public String reason() {
		return this.timedOut ? "bank_timeout" : "bank_error";
	}

}
