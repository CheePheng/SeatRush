package dev.seatrush.engine.payments;

import org.jspecify.annotations.Nullable;

/**
 * What the engine did with one copy of a bank callback.
 * @param known whether the payment belongs to a show this engine runs
 * @param recorded whether this copy was the first of its event (a second copy changes nothing)
 * @param settlement where the payment stands afterwards, if it is known
 */
public record CallbackResult(boolean known, boolean recorded, @Nullable Settlement settlement) {

	static CallbackResult unknown() {
		return new CallbackResult(false, false, null);
	}

}
