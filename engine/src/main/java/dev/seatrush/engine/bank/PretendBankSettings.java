package dev.seatrush.engine.bank;

import java.time.Duration;

/**
 * Pretend Bank's timings (ARCHITECTURE.md 6.4). All are wall-clock time.
 * @param lateAnswer how long a charge staged with {@code answer-late} waits, once committed, before
 * it answers: longer than the engine's read timeout, so the engine's read times out
 * @param firstCallback when the first copy of an event is due, after the bank answered
 * @param firstCallbackAfterLate the same after a late answer, so that the visitor's retry normally
 * comes first
 * @param secondCallbackMin the shortest gap between an event's first copy and its second
 * @param secondCallbackMax the longest such gap
 * @param redeliverAfter when a copy the engine did not take (an error, or no answer) is sent again
 * @param deliverEvery how often the sender looks for events that are due
 */
public record PretendBankSettings(Duration lateAnswer, Duration firstCallback, Duration firstCallbackAfterLate,
		Duration secondCallbackMin, Duration secondCallbackMax, Duration redeliverAfter, Duration deliverEvery) {

	/**
	 * A late answer after 6 s, against the engine's 4 s read timeout; callbacks 2 s after an answer,
	 * or 10 s after a late one (16 s after the charge), each sent twice, 1 to 3 s apart.
	 */
	public static final PretendBankSettings STANDARD = new PretendBankSettings(Duration.ofSeconds(6),
			Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(1), Duration.ofSeconds(3),
			Duration.ofSeconds(1), Duration.ofMillis(250));

}
