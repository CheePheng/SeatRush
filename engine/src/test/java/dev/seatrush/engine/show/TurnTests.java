package dev.seatrush.engine.show;

import java.time.Duration;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.seats.HoldOutcome;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * The visitor's turn (D19, ARCHITECTURE.md 6.1, 6.3; added after M4's third review, which found no test
 * of turns): a turn that runs out makes the visitor done as {@code turn_lost} and lets the next buyer
 * in; each extension adds a turn's length to the turn, up to the extensions allowed; and the refusals
 * no other test reaches: a turn extended while holding a seat, and a payment from the queue, are
 * {@code not_your_turn}. ({@code ApiContractTests} covers, over HTTP, a hold and a turn extension
 * before the doors open ({@code not_your_turn}), a skip during the turn ({@code not_in_queue}) and the
 * shipped cap of 10 turn extensions ({@code no_extensions_left}).)
 *
 * <p>One seat and one bot, which joins at the doors and thinks for 10 minutes once admitted, so it
 * never takes the seat; turns and holds of 1 s and 2 extensions; on a wall clock moved by hand in
 * steps of 50 ms, as real time would. The doors open at 500 ms.
 */
@ShowTest
class TurnTests {

	static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 1L), Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("timers.turnMs", 1_000L),
			Map.entry("timers.holdMs", 1_000L), Map.entry("timers.extensions", 2L), Map.entry("bots.count", 1L),
			Map.entry("bots.waitingAtDoors", 1L), Map.entry("bots.thinkMinMs", 600_000L),
			Map.entry("bots.thinkMaxMs", 600_000L), Map.entry("bots.stagedPaymentsPer100", 0L),
			Map.entry("bots.stopAfterWallMs", 2_000L)));

	@Autowired
	private ShowService shows;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aTurnThatRunsOutMakesTheVisitorDoneAsTurnLostAndLetsTheNextBuyerIn() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = this.shows.create(seed(true), SETTINGS, wall);
		try {
			wall.advanceMs(500);
			BuyerView turn = await(show, (view) -> view.phase().equals("turn"));
			assertThat(turn.place()).isEqualTo(1);
			assertThat(turn.turnEndsAtMs()).isEqualTo(1_500L);
			stepTo(wall, show, 1_450);
			assertThat(show.view(show.visitorId()).phase()).isEqualTo("turn");
			stepTo(wall, show, 1_600);
			BuyerView lost = await(show, (view) -> view.phase().equals("done"));
			stepTo(wall, show, 1_800);
			Map<String, Object> bot = this.jdbc
				.sql("SELECT admission_seq, admitted_at_ms FROM buyers WHERE show_id = :showId AND kind = 'BOT'")
				.param("showId", show.id())
				.query()
				.singleRow();
			System.out.println("turns: the visitor at " + lost.showTimeMs() + " ms: phase " + lost.phase() + ", outcome "
					+ lost.outcome() + "; the bot " + bot);
			assertThat(lost.outcome()).isEqualTo("turn_lost");
			// The seat the visitor's turn kept from the gate goes to the next buyer once the turn has run out.
			assertThat(bot.get("admission_seq")).isEqualTo(2);
			assertThat(((Number) bot.get("admitted_at_ms")).longValue()).isGreaterThanOrEqualTo(1_500L);
			stepTo(wall, show, 3_000);
			ShowResult result = show.result().get(30, TimeUnit.SECONDS);
			System.out.println("turns: result " + result.json());
			assertThat(this.jdbc.sql("SELECT outcome FROM buyers WHERE show_id = :showId AND kind = 'VISITOR'")
				.param("showId", show.id())
				.query(String.class)
				.single()).isEqualTo("turn_lost");
			assertThat(result.count("outOfOrderAdmissions")).isZero();
		}
		finally {
			end(show, wall);
		}
	}

	@Test
	void eachExtensionAddsATurnsLengthUpToTheExtensionsAllowed() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = this.shows.create(seed(true), SETTINGS, wall);
		try {
			wall.advanceMs(500);
			await(show, (view) -> view.phase().equals("turn"));
			assertThat(show.extendTurn()).isEqualTo(2_500L);
			assertThat(show.extendTurn()).isEqualTo(3_500L);
			assertThatExceptionOfType(ShowActionRefused.class).isThrownBy(show::extendTurn)
				.satisfies((refused) -> assertThat(refused.code()).isEqualTo("no_extensions_left"));
			BuyerView extended = show.view(show.visitorId());
			assertThat(extended.turnEndsAtMs()).isEqualTo(3_500L);
			assertThat(extended.turnExtensionsLeft()).isZero();
			// The turn runs to its new end, and no further.
			stepTo(wall, show, 3_450);
			assertThat(show.view(show.visitorId()).phase()).isEqualTo("turn");
			stepTo(wall, show, 3_600);
			BuyerView lost = await(show, (view) -> view.phase().equals("done"));
			System.out.println("turns: extended to " + extended.turnEndsAtMs() + " ms; at " + lost.showTimeMs()
					+ " ms: phase " + lost.phase() + ", outcome " + lost.outcome());
			assertThat(lost.outcome()).isEqualTo("turn_lost");
		}
		finally {
			end(show, wall);
		}
	}

	@Test
	void aTurnExtendedWhileHoldingASeatOrAPaymentFromTheQueueIsNotYourTurn() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		LiveShow queued = this.shows.create(seed(false), SETTINGS, wall);
		try {
			wall.advanceMs(500);
			BuyerView waiting = await(queued, (view) -> view.phase().equals("queue"));
			assertThat(waiting.place()).isEqualTo(2);
			// Refused at once, on a thread of its own: a payment let through from the queue waits for the
			// buyer's admission, which here would never come, since show time moves only when this test
			// moves it (a TimeoutException then fails the test, where it would otherwise hang).
			CompletableFuture<PaymentAnswer> paid = CompletableFuture
				.supplyAsync(() -> queued.pay(UUID.randomUUID().toString(), UUID.randomUUID(), SETTINGS.priceCoins()));
			assertThatExceptionOfType(ExecutionException.class).isThrownBy(() -> paid.get(10, TimeUnit.SECONDS))
				.withCauseInstanceOf(ShowActionRefused.class)
				.satisfies((thrown) -> assertThat(((ShowActionRefused) thrown.getCause()).code()).isEqualTo("not_your_turn"));
		}
		finally {
			end(queued, wall);
		}
		ManualWallClock holdingWall = new ManualWallClock();
		LiveShow holding = this.shows.create(seed(true), SETTINGS, holdingWall);
		try {
			holdingWall.advanceMs(500);
			await(holding, (view) -> view.phase().equals("turn"));
			assertThat(holding.hold(1, false)).isInstanceOf(HoldOutcome.Held.class);
			assertThat(holding.view(holding.visitorId()).phase()).isEqualTo("held");
			assertThatExceptionOfType(ShowActionRefused.class).isThrownBy(holding::extendTurn)
				.satisfies((refused) -> assertThat(refused.code()).isEqualTo("not_your_turn"));
			assertThat(holding.view(holding.visitorId()).turnExtensionsLeft()).isEqualTo(2);
		}
		finally {
			end(holding, holdingWall);
		}
	}

	/**
	 * A seed whose shuffle puts the visitor first (or second) of the two in the waiting room: the
	 * show's first split stream shuffles it (Fisher-Yates), and with two buyers its one draw decides.
	 */
	private static long seed(boolean visitorFirst) {
		long seed = 1;
		while (new SplittableRandom(seed).split().nextInt(2) != (visitorFirst ? 1 : 0)) {
			seed++;
		}
		return seed;
	}

	/** Moves show time on in steps of 50 ms, giving the show's threads a moment after each, as real time would. */
	private static void stepTo(ManualWallClock wall, LiveShow show, long showTimeMs) throws InterruptedException {
		while (show.clock().nowMs() < showTimeMs) {
			wall.advanceMs(Math.min(50, showTimeMs - show.clock().nowMs()));
			Thread.sleep(30);
		}
	}

	private static BuyerView await(LiveShow show, Predicate<BuyerView> until) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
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

	/** Ends the show if it is still running: the visitor leaves, and the bots' stop comes. */
	private static void end(LiveShow show, ManualWallClock wall) {
		try {
			if (!show.result().isDone()) {
				show.leave(show.visitorId());
				wall.advanceMs(200_000);
			}
			show.result().get(60, TimeUnit.SECONDS);
		}
		catch (Exception ex) {
			System.out.println("turns: the show did not end cleanly: " + ex);
		}
	}

}
