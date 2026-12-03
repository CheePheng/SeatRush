package dev.seatrush.engine.show;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.seats.HoldOutcome;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * A small show, on real time, that makes the gate stop: one seat, which the visitor (alone in the
 * waiting room, so first in the queue) holds as soon as their turn comes, while 30 bots arrive in the
 * 3 s after the doors open. Free seats never outnumber the buyers choosing again, so nobody else is
 * admitted, and once the estimate's window holds no admission the rate is 0: a bot arriving then gets
 * no estimate, and the wait log ({@code buyers}) marks it ({@code estimate_basis = 'none'},
 * {@code first_estimate_ms} null). ARCHITECTURE.md 6.2.
 */
@ShowTest
class LiveShowTests {

	/** Doors at 0.5 s, a window of 1 s, history needed 0.2 s; bots think 0.1 s. */
	static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 1L), Map.entry("queue.doorsOpenAtMs", 500L),
			Map.entry("queue.estimateWindowMs", 1_000L), Map.entry("queue.estimateMinHistoryMs", 200L),
			Map.entry("bots.count", 30L), Map.entry("bots.waitingAtDoors", 0L), Map.entry("bots.arrivalsOverMs", 3_000L),
			Map.entry("bots.thinkMinMs", 100L), Map.entry("bots.thinkMaxMs", 100L),
			Map.entry("bots.snapshotEveryMs", 100L)));

	@Autowired
	private ShowService shows;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aBuyerWhoArrivesWhileTheRateIsZeroGetsNoEstimateAndIsMarkedInTheWaitLog() throws Exception {
		LiveShow show = this.shows.create(7, SETTINGS, WallClock.system());
		BuyerView turn = await(show, (view) -> !view.phase().equals("doors") && !view.phase().equals("queue"));
		assertThat(turn.phase()).isEqualTo("turn");
		assertThat(turn.place()).isEqualTo(1);
		assertThat(turn.firstEstimateMs()).isZero();
		assertThat(turn.firstEstimateBasis()).isEqualTo("gate_rate");
		HoldOutcome held = show.hold(1, false);
		assertThat(held).isInstanceOf(HoldOutcome.Held.class);
		UUID holdId = ((HoldOutcome.Held) held).holdId();

		// Every bot has arrived by 3.5 s; wait for them, and a little more.
		long doors = SETTINGS.queue().doorsOpenAtMs();
		awaitShowTime(show, doors + SETTINGS.bots().arrivalsOverMs() + 300);
		List<Map<String, Object>> bots = this.jdbc.sql("""
				SELECT arrived_at_ms, place, first_estimate_ms, estimate_basis, admission_seq FROM buyers
				 WHERE show_id = :showId AND kind = 'BOT' ORDER BY place""")
			.param("showId", show.id())
			.query()
			.listOfRows();
		System.out.println("rate 0: the visitor holds the only seat; the bots' wait log: " + bots);
		assertThat(bots).hasSize(30);
		assertThat(bots).allSatisfy((bot) -> assertThat(bot.get("admission_seq")).isNull());
		// Arrived over a second after the visitor's admission at the doors (the window): no estimate.
		List<Map<String, Object>> late = bots.stream().filter((bot) -> arrivedAt(bot) >= doors + 1_100).toList();
		assertThat(late).isNotEmpty().allSatisfy((bot) -> {
			assertThat(bot.get("estimate_basis")).isEqualTo("none");
			assertThat(bot.get("first_estimate_ms")).isNull();
		});
		// Arrived after 0.2 s of history and well inside the window: measured, from the one admission.
		List<Map<String, Object>> measured = bots.stream()
			.filter((bot) -> arrivedAt(bot) >= doors + 300 && arrivedAt(bot) <= doors + 800)
			.toList();
		assertThat(measured).allSatisfy((bot) -> assertThat(bot.get("estimate_basis")).isEqualTo("measured"));
		// Before 0.2 s of history: the gate's rate.
		assertThat(bots.stream().filter((bot) -> arrivedAt(bot) < doors + 150))
			.allSatisfy((bot) -> assertThat(bot.get("estimate_basis")).isEqualTo("gate_rate"));
		System.out.println("rate 0: " + late.size() + " bots arrived over 1.1 s after the doors opened, each marked "
				+ "'none' with no estimate; " + measured.size() + " arrived 0.3 to 0.8 s after, each 'measured'");

		// The visitor pays (the staged timeout, then the retry); the show sells out and ends.
		String key = UUID.randomUUID().toString();
		PaymentAnswer staged = show.pay(key, holdId, SETTINGS.priceCoins());
		assertThat(staged.status()).isEqualTo(202);
		assertThat(show.pay(key, holdId, SETTINGS.priceCoins()).status()).isEqualTo(201);
		ShowResult result = show.result().get(60, TimeUnit.SECONDS);
		System.out.println("rate 0: result " + result.json());
		assertThat(result.fields()).containsEntry("endReason", "sold_out").containsEntry("checkComplete", true);
		assertThat(result.count("sold")).isEqualTo(1);
		assertThat(result.count("outOfOrderAdmissions")).isZero();
		// noEstimate counts every buyer who never got an estimate, admitted or not: here the bots marked
		// 'none', none of them admitted (since M4's review; it counted admitted buyers only, and said 0).
		long markedNone = this.jdbc.sql("""
				SELECT count(*) FROM buyers WHERE show_id = :showId AND place IS NOT NULL AND estimate_basis = 'none'""")
			.param("showId", show.id())
			.query(Long.class)
			.single();
		Object noEstimate = path(result.fields(), "estimateError", "noEstimate");
		System.out.println("rate 0: " + markedNone + " buyers marked 'none' in the wait log; the result's noEstimate "
				+ noEstimate);
		assertThat(markedNone).isGreaterThanOrEqualTo(late.size());
		assertThat(noEstimate).isInstanceOf(Number.class);
		assertThat(((Number) noEstimate).longValue()).isEqualTo(markedNone);
		assertThat(this.jdbc.sql("""
				SELECT count(*) FROM buyers WHERE show_id = :showId AND kind = 'BOT' AND outcome = 'sold_out'""")
			.param("showId", show.id())
			.query(Long.class)
			.single()).isEqualTo(30);
		assertThatExceptionOfType(ShowActionRefused.class).isThrownBy(show::skip)
			.satisfies((refused) -> assertThat(refused.code()).isEqualTo("show_ended"));
	}

	private static long arrivedAt(Map<String, Object> bot) {
		return ((Number) Objects.requireNonNull(bot.get("arrived_at_ms"))).longValue();
	}

	static BuyerView await(LiveShow show, Predicate<BuyerView> until) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (true) {
			BuyerView view = show.view(show.visitorId());
			if (until.test(view)) {
				return view;
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("The visitor's view never got there: " + view);
			}
			Thread.sleep(10);
		}
	}

	static void awaitShowTime(LiveShow show, long showTimeMs) throws InterruptedException {
		show.clock().awaitShowTime(showTimeMs);
	}

	static @Nullable Object path(Map<String, Object> map, String... keys) {
		Object value = map;
		for (String key : keys) {
			value = (value instanceof Map<?, ?> nested) ? nested.get(key) : null;
		}
		return value;
	}

}
