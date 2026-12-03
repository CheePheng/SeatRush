package dev.seatrush.engine.bots;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import dev.seatrush.engine.show.ShowSettings;

/**
 * One bot's plan (ARCHITECTURE.md Section 8), drawn from the show's seed: when it arrives, how long
 * it thinks once admitted, which seats it prefers, whether its payment is staged to time out, and how
 * long it waits before retrying one that did. The seed fixes the plans, not which thread wins a race,
 * so a seed does not replay a show exactly.
 * @param index the bot's number in its show, from 0
 * @param inWaitingRoom whether it is in the waiting room when the doors open
 * @param arrivalAtMs show time of its arrival: 0 for the waiting room; otherwise after the doors open,
 * spread evenly over {@code arrivalsOverMs}
 * @param thinkMs show time it thinks, once admitted, before it picks a seat
 * @param seatChoice in [0, 1): where in its snapshot of free seats it looks first, the snapshot's
 * best seats far more often than its worst (front and centre are preferred)
 * @param stagedPayment whether its payment is staged to time out (8 in 100 as shipped)
 * @param retryAfterMs show time it waits before retrying a payment that timed out, with the same key
 */
public record BotPlan(int index, boolean inWaitingRoom, long arrivalAtMs, long thinkMs, double seatChoice,
		boolean stagedPayment, long retryAfterMs) {

	/**
	 * Every bot's plan for a show, in bot order. The first {@code waitingAtDoors} bots are in the
	 * waiting room. Each plan has its own stream, split from {@code plans}, so a plan never depends on
	 * the draws of another.
	 */
	public static List<BotPlan> plans(SplittableRandom plans, ShowSettings settings) {
		ShowSettings.Bots bots = settings.bots();
		long doorsOpenAtMs = settings.queue().doorsOpenAtMs();
		List<BotPlan> all = new ArrayList<>(bots.count());
		for (int i = 0; i < bots.count(); i++) {
			SplittableRandom random = plans.split();
			boolean waiting = i < bots.waitingAtDoors();
			long arrival = waiting ? 0 : doorsOpenAtMs + 1 + random.nextLong(bots.arrivalsOverMs());
			long think = bots.thinkMinMs() + random.nextLong(bots.thinkMaxMs() - bots.thinkMinMs() + 1);
			double choice = random.nextDouble();
			boolean staged = random.nextInt(100) < bots.stagedPaymentsPer100();
			long retry = bots.retryMinMs() + random.nextLong(bots.retryMaxMs() - bots.retryMinMs() + 1);
			all.add(new BotPlan(i, waiting, arrival, think, choice, staged, retry));
		}
		return all;
	}

}
