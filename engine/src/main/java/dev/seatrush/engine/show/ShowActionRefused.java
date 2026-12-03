package dev.seatrush.engine.show;

/**
 * A buyer's action that the show refuses in its current step (ARCHITECTURE.md Section 5's codes):
 * {@code not_in_queue}, {@code not_your_turn}, {@code no_extensions_left}, {@code show_ended}.
 * M5 maps the code to its HTTP answer.
 */
public final class ShowActionRefused extends RuntimeException {

	private final String code;

	public ShowActionRefused(String code, String message) {
		super(message);
		this.code = code;
	}

	public String code() {
		return this.code;
	}

}
