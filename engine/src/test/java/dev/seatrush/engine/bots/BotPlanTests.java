package dev.seatrush.engine.bots;

import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import dev.seatrush.engine.show.ShowSettings;
import dev.seatrush.engine.show.TestSettings;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The bots' plans (ARCHITECTURE.md Section 8, "As built in M4"; added after M4's third review, which
 * found that no test touched {@link BotPlan}): drawn from the show's seed, so the same seed gives the
 * same plans; the first 360 in the waiting room, the other 2,640 arriving over the 60 s after the doors
 * open; think times of 1 to 4 s and retries after 1 to 3 s, of show time; 8 payments in 100 staged; and
 * each plan from its own stream, so a plan never depends on the draws of another. Plain arithmetic on
 * the shipped settings, with fixed seeds, so every number here is the same on every run.
 */
class BotPlanTests {

	static final ShowSettings SHIPPED = ShowSettings.standard();

	static final long[] SEEDS = { 1, 81_273, -4_005_695_991_290_365_209L };

	@Test
	void theSameSeedGivesTheSamePlansAndAnotherSeedOtherPlans() {
		List<BotPlan> plans = BotPlan.plans(new SplittableRandom(81_273), SHIPPED);
		assertThat(BotPlan.plans(new SplittableRandom(81_273), SHIPPED)).isEqualTo(plans);
		List<BotPlan> other = BotPlan.plans(new SplittableRandom(81_274), SHIPPED);
		long same = 0;
		for (int i = 0; i < plans.size(); i++) {
			if (plans.get(i).thinkMs() == other.get(i).thinkMs()) {
				same++;
			}
		}
		// Think times are drawn from 3,001 values: another seed matches a few by chance, not most.
		assertThat(same).isLessThan(30);
	}

	@Test
	void everyPlanIsWithinTheShippedSettings() {
		ShowSettings.Bots bots = SHIPPED.bots();
		long doors = SHIPPED.queue().doorsOpenAtMs();
		assertThat(bots.count()).isEqualTo(3_000);
		assertThat(bots.waitingAtDoors()).isEqualTo(360);
		for (long seed : SEEDS) {
			List<BotPlan> plans = BotPlan.plans(new SplittableRandom(seed), SHIPPED);
			assertThat(plans).hasSize(3_000);
			for (int i = 0; i < plans.size(); i++) {
				BotPlan plan = plans.get(i);
				assertThat(plan.index()).isEqualTo(i);
				assertThat(plan.inWaitingRoom()).as("bot %d", i).isEqualTo(i < 360);
				if (plan.inWaitingRoom()) {
					assertThat(plan.arrivalAtMs()).isZero();
				}
				else {
					assertThat(plan.arrivalAtMs()).as("bot %d", i).isBetween(doors + 1, doors + bots.arrivalsOverMs());
				}
				assertThat(plan.thinkMs()).isBetween(bots.thinkMinMs(), bots.thinkMaxMs());
				assertThat(plan.retryAfterMs()).isBetween(bots.retryMinMs(), bots.retryMaxMs());
				assertThat(plan.seatChoice()).isGreaterThanOrEqualTo(0.0).isLessThan(1.0);
			}
		}
	}

	/**
	 * The draws cover their ranges evenly: the arrivals in each tenth of the 60 s (264 expected of the
	 * 2,640), think times and retries across their ranges (means 2,500 ms and 2,000 ms), seat choices
	 * (mean 0.5), and 8 staged payments in 100 (240 expected of 3,000). The bounds are about four
	 * standard deviations wide, so a fair draw stays within them; they hold for these fixed seeds.
	 */
	@Test
	void theDrawsSpreadAsTheSettingsSay() {
		ShowSettings.Bots bots = SHIPPED.bots();
		long doors = SHIPPED.queue().doorsOpenAtMs();
		for (long seed : SEEDS) {
			List<BotPlan> plans = BotPlan.plans(new SplittableRandom(seed), SHIPPED);
			int[] tenths = new int[10];
			long thinkSum = 0;
			long retrySum = 0;
			double choiceSum = 0;
			int staged = 0;
			for (BotPlan plan : plans) {
				if (!plan.inWaitingRoom()) {
					tenths[(int) ((plan.arrivalAtMs() - doors - 1) * 10 / bots.arrivalsOverMs())]++;
				}
				thinkSum += plan.thinkMs();
				retrySum += plan.retryAfterMs();
				choiceSum += plan.seatChoice();
				staged += plan.stagedPayment() ? 1 : 0;
			}
			System.out.println("bot plans, seed " + seed + ": arrivals per 6 s " + java.util.Arrays.toString(tenths)
					+ "; mean think " + thinkSum / plans.size() + " ms, mean retry " + retrySum / plans.size()
					+ " ms, mean seat choice " + String.format("%.3f", choiceSum / plans.size()) + "; staged " + staged);
			for (int count : tenths) {
				assertThat(count).isBetween(200, 330);
			}
			assertThat(thinkSum / plans.size()).isBetween(2_430L, 2_570L);
			assertThat(retrySum / plans.size()).isBetween(1_950L, 2_050L);
			assertThat(choiceSum / plans.size()).isBetween(0.47, 0.53);
			assertThat(staged).isBetween(180, 300);
		}
	}

	/**
	 * Each plan has its own stream, split from the show's, so no plan depends on how many draws another
	 * made: a bot in the waiting room draws no arrival time, yet with nobody in the waiting room the
	 * bots after the first 360 have the same plans; and a show with fewer bots has the same first plans.
	 */
	@Test
	void eachPlanComesFromItsOwnStream() {
		ShowSettings noneWaiting = TestSettings.with(Map.of("bots.waitingAtDoors", 0L));
		ShowSettings fewer = TestSettings.with(Map.of("bots.count", 400L));
		for (long seed : SEEDS) {
			List<BotPlan> all = BotPlan.plans(new SplittableRandom(seed), SHIPPED);
			List<BotPlan> arriving = BotPlan.plans(new SplittableRandom(seed), noneWaiting);
			assertThat(arriving.subList(360, 3_000)).isEqualTo(all.subList(360, 3_000));
			assertThat(arriving.subList(0, 360)).noneMatch(BotPlan::inWaitingRoom);
			assertThat(BotPlan.plans(new SplittableRandom(seed), fewer)).isEqualTo(all.subList(0, 400));
		}
	}

}
