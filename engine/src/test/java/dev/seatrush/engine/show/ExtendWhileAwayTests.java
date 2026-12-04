package dev.seatrush.engine.show;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.seats.ExtendOutcome;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.ShowSeats;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The visitor extends their hold while their page goes away (D19, 6.1; added after M5's review, which
 * found by reading that an extension could write its end to memory after the away's push had written
 * the pushed end, so that memory lost the push the database kept). The two are one after the other:
 * the end the show keeps in memory is the end the database has, and the hold pauses. Past the
 * extension's end, within the pause, the conductor leaves the visitor holding the seat the database
 * holds for them, and the first poll gives the hold what it had left at the away.
 *
 * <p>How the order is made: a stand-in seat service lets the extension's statement run, then holds the
 * extension back for up to a second while the away does what it can meanwhile. On a wall clock moved
 * by hand: two seats, no bots, the doors at 500 ms, holds of 20 s, the shipped pause of 3 minutes.
 */
@ShowTest
class ExtendWhileAwayTests {

	private static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 2L), Map.entry("queue.doorsOpenAtMs", 500L),
			Map.entry("timers.holdMs", 20_000L), Map.entry("bots.count", 0L), Map.entry("bots.waitingAtDoors", 0L)));

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private TransactionTemplate transactions;

	@Autowired
	private OpenShows openShows;

	@Autowired
	private PaymentService payments;

	@Autowired
	private ShowStore store;

	@Autowired
	private ShowCheck check;

	@Autowired
	private JsonMapper json;

	@Autowired
	private Clock clock;

	@Test
	void anExtensionThatRunsWhileThePageGoesAwayKeepsThePushedEndAndTheHoldPauses() throws Exception {
		CountDownLatch extendedInTheDatabase = new CountDownLatch(1);
		CountDownLatch goOn = new CountDownLatch(1);
		SeatService seats = new SeatService(this.jdbc, this.transactions, this.openShows) {

			@Override
			public ExtendOutcome extend(ShowSeats show, UUID buyerId, UUID holdId) {
				ExtendOutcome outcome = super.extend(show, buyerId, holdId);
				extendedInTheDatabase.countDown();
				try {
					goOn.await(10, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				return outcome;
			}

		};
		ShowService shows = new ShowService(seats, this.payments, this.store, this.check, this.openShows, SETTINGS,
				this.json, this.clock);
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = shows.create(21, SETTINGS, wall);
		try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			LiveShowTests.await(show, (view) -> view.phase().equals("turn"));
			HoldOutcome.Held held = (HoldOutcome.Held) show.hold(1, false);
			long extendedEnd = held.heldUntilMs() + SETTINGS.timers().holdMs();

			CompletableFuture<ExtendOutcome> extension = CompletableFuture
				.supplyAsync(() -> show.extendHold(held.holdId()), threads);
			assertThat(extendedInTheDatabase.await(10, TimeUnit.SECONDS)).as("the extension's statement ran").isTrue();
			CompletableFuture<Long> away = CompletableFuture.supplyAsync(() -> show.away(show.visitorId()), threads);
			boolean awayDuringTheExtension = doneWithin(away, 1_000);
			goOn.countDown();
			ExtendOutcome extended = extension.get(10, TimeUnit.SECONDS);
			long pauseLeft = away.get(10, TimeUnit.SECONDS);
			BuyerView paused = show.view(show.visitorId());
			long pushedEnd = heldUntil(show, held.holdId());

			// Past the extension's end, within the pause.
			stepTo(wall, show, extendedEnd + 1_000);
			BuyerView later = show.view(show.visitorId());
			String seat = seatStatus(show);
			// Back: the first poll.
			show.polled(show.visitorId());
			BuyerView back = show.view(show.visitorId());
			long endAfterReturn = heldUntil(show, held.holdId());
			System.out.println("extend while away: the away " + (awayDuringTheExtension ? "ran during" : "waited for")
					+ " the extension (" + extended + "); the hold's end: held until " + held.heldUntilMs()
					+ ", extended to " + extendedEnd + ", pushed by " + pauseLeft + " ms: in memory "
					+ paused.heldUntilMs() + ", in the database " + pushedEnd + "; at " + later.showTimeMs() + " ms: phase "
					+ later.phase() + ", seat 1 " + seat + "; back at " + back.showTimeMs() + " ms: phase " + back.phase()
					+ ", held until " + back.heldUntilMs() + " (database " + endAfterReturn + ")");

			assertThat(extended).isEqualTo(new ExtendOutcome.Extended(extendedEnd, SETTINGS.timers().extensions() - 1));
			assertThat(pauseLeft).isEqualTo(SETTINGS.timers().awayLimitMs());
			assertThat(pushedEnd).isEqualTo(extendedEnd + pauseLeft);
			assertThat(paused.heldUntilMs()).as("the hold's end in memory").isEqualTo(pushedEnd);
			assertThat(later.phase()).as("the visitor, past the extension's end within the pause").isEqualTo("held");
			assertThat(later.holdId()).isEqualTo(held.holdId());
			assertThat(seat).isEqualTo("HELD");
			assertThat(back.phase()).isEqualTo("held");
			assertThat(back.paused()).isFalse();
			assertThat(back.heldUntilMs()).isEqualTo(endAfterReturn);
			// What the hold had left at the away (no wall time had passed since the extension).
			assertThat(back.heldUntilMs() - back.showTimeMs()).isEqualTo(extendedEnd - paused.showTimeMs());
		}
		finally {
			goOn.countDown();
			end(show);
			shows.destroy();
		}
	}

	private static boolean doneWithin(CompletableFuture<?> future, long ms) throws Exception {
		try {
			future.get(ms, TimeUnit.MILLISECONDS);
			return true;
		}
		catch (TimeoutException ex) {
			return false;
		}
	}

	private long heldUntil(LiveShow show, UUID holdId) {
		Long until = this.jdbc.sql("SELECT held_until_ms FROM seats WHERE show_id = :showId AND hold_id = :holdId")
			.param("showId", show.id())
			.param("holdId", holdId)
			.query(Long.class)
			.single();
		return (until != null) ? until : -1;
	}

	private String seatStatus(LiveShow show) {
		return this.jdbc.sql("SELECT status FROM seats WHERE show_id = :showId AND seat_id = 1")
			.param("showId", show.id())
			.query(String.class)
			.single();
	}

	/** Moves show time on in steps of 1 s, giving the show's threads a moment after each. */
	private static void stepTo(ManualWallClock wall, LiveShow show, long showTimeMs) throws InterruptedException {
		while (show.clock().nowMs() < showTimeMs) {
			wall.advanceMs(Math.min(1_000, showTimeMs - show.clock().nowMs()));
			Thread.sleep(30);
		}
		Thread.sleep(200);
	}

	/** Ends the show: the visitor leaves. */
	private static void end(LiveShow show) {
		show.leave(show.visitorId());
		try {
			System.out.println("extend while away: result " + show.result().get(60, TimeUnit.SECONDS).json());
		}
		catch (Exception ex) {
			System.out.println("extend while away: the show did not end cleanly: " + ex);
		}
	}

}
