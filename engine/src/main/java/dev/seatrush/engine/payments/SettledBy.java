package dev.seatrush.engine.payments;

import java.util.Locale;

/** Which of the four paths settled a payment (ARCHITECTURE.md 6.4, D36): {@code settledBy}. */
public enum SettledBy {

	/** The bank's answer to the pay request. */
	ANSWER,

	/** The visitor's retry with the same key (or another request for the same hold). */
	RETRY,

	/** Pretend Bank's callback. */
	CALLBACK,

	/** The reconciler. */
	RECONCILER;

	/** The name in the database and in API payloads, such as {@code retry}. */
	public String apiName() {
		return name().toLowerCase(Locale.ROOT);
	}

	static SettledBy of(String name) {
		return valueOf(name.toUpperCase(Locale.ROOT));
	}

}
