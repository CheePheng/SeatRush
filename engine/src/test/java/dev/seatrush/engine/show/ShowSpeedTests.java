package dev.seatrush.engine.show;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.SeatService;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code shows.speed} records the clock's speed (ARCHITECTURE.md 6.1) when a fast-forward ends
 * anywhere, not only at the visitor's admission (added after M4's review). The two ways it ends
 * otherwise: the show sells out while the visitor still waits in the queue (the visitor is done,
 * {@code sold_out}), and the show ends while the visitor still waits (here at its ceiling). Before,
 * the row said 8 until the show's end wrote 1, after the wait for the show's payments. A store that
 * records each speed written, and the speed the row held just before the show's end, shows it.
 *
 * <p>One seat; one bot, first in the queue, and the visitor second, who skips the wait.
 */
@ShowTest
class ShowSpeedTests {

	@Autowired
	private SeatService seats;

	@Autowired
	private PaymentService payments;

	@Autowired
	private ShowCheck check;

	@Autowired
	private OpenShows openShows;

	@Autowired
	private JsonMapper json;

	@Autowired
	private Clock clock;

	@Autowired
	private JdbcClient jdbc;

	/** The bot thinks 2 s of show time, then buys the only seat (its payment not staged): a sell-out. */
	@Test
	void aFastForwardThatEndsAtASellOutWithTheVisitorInTheQueueIsWrittenThen() throws Exception {
		ShowSettings settings = settings(Map.entry("bots.thinkMinMs", 2_000L), Map.entry("bots.thinkMaxMs", 2_000L));
		RecordingStore store = new RecordingStore(this.jdbc);
		ShowService shows = shows(store, settings);
		try {
			LiveShow show = shows.create(botFirst(), settings, WallClock.system());
			// The bot admitted at the doors and choosing; the visitor waiting behind it.
			BuyerView queued = LiveShowTests.await(show, (view) -> view.phase().equals("queue") && view.choosing() == 1);
			assertThat(queued.place()).isEqualTo(2);
			show.skip();
			ShowResult result = show.result().get(60, TimeUnit.SECONDS);
			BuyerView end = show.view(show.visitorId());
			System.out.println("speed: sold out with the visitor in the queue: speeds written " + store.speeds
					+ ", the row's speed just before the show's end " + store.speedBeforeEnd + "; the visitor "
					+ end.outcome() + "; result " + result.json());
			assertThat(result.fields()).containsEntry("endReason", "sold_out");
			assertThat(end.outcome()).isEqualTo("sold_out");
			assertThat(store.speeds).containsExactly(8, 1);
			assertThat(store.speedBeforeEnd).isEqualTo(1);
		}
		finally {
			shows.destroy();
		}
	}

	/** The bot thinks for ever; the show's ceiling, 5 s of wall time, ends the show while the visitor waits. */
	@Test
	void aFastForwardThatEndsWithTheShowIsWrittenBeforeTheEndWaitsForPayments() throws Exception {
		ShowSettings settings = settings(Map.entry("bots.thinkMinMs", 600_000L), Map.entry("bots.thinkMaxMs", 600_000L),
				Map.entry("limits.showCeilingWallMs", 5_000L));
		RecordingStore store = new RecordingStore(this.jdbc);
		ShowService shows = shows(store, settings);
		ManualWallClock wall = new ManualWallClock();
		try {
			LiveShow show = shows.create(botFirst(), settings, wall);
			wall.advanceMs(settings.queue().doorsOpenAtMs());
			BuyerView queued = LiveShowTests.await(show, (view) -> view.phase().equals("queue") && view.choosing() == 1);
			assertThat(queued.place()).isEqualTo(2);
			show.skip();
			wall.advanceMs(settings.limits().showCeilingWallMs());
			ShowResult result = show.result().get(60, TimeUnit.SECONDS);
			System.out.println("speed: the show ended at its ceiling with the visitor in the queue: speeds written "
					+ store.speeds + ", the row's speed just before the show's end " + store.speedBeforeEnd + "; result "
					+ result.json());
			assertThat(result.fields()).containsEntry("endReason", "time_cap");
			assertThat(store.speeds).containsExactly(8, 1);
			assertThat(store.speedBeforeEnd).isEqualTo(1);
		}
		finally {
			shows.destroy();
		}
	}

	@SafeVarargs
	private static ShowSettings settings(Map.Entry<String, Long>... more) {
		Map<String, Long> changes = new HashMap<>(Map.ofEntries(Map.entry("hall.rows", 1L),
				Map.entry("hall.seatsPerRow", 1L), Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("bots.count", 1L),
				Map.entry("bots.waitingAtDoors", 1L), Map.entry("bots.stagedPaymentsPer100", 0L)));
		for (Map.Entry<String, Long> change : more) {
			changes.put(change.getKey(), change.getValue());
		}
		return TestSettings.with(changes);
	}

	private ShowService shows(ShowStore store, ShowSettings settings) {
		return new ShowService(this.seats, this.payments, store, this.check, this.openShows, settings, this.json,
				this.clock);
	}

	/** A seed whose shuffle puts the bot first and the visitor second (LiveShow's first split stream). */
	private static long botFirst() {
		long seed = 1;
		while (new SplittableRandom(seed).split().nextInt(2) != 0) {
			seed++;
		}
		return seed;
	}

	/** The show's store, recording each speed it writes and the speed the row held just before the show's end. */
	static final class RecordingStore extends ShowStore {

		final List<Integer> speeds = new CopyOnWriteArrayList<>();

		volatile @Nullable Integer speedBeforeEnd;

		private final JdbcClient jdbc;

		RecordingStore(JdbcClient jdbc) {
			super(jdbc);
			this.jdbc = jdbc;
		}

		@Override
		public void speed(UUID showId, int speed) {
			this.speeds.add(speed);
			super.speed(showId, speed);
		}

		@Override
		public boolean end(UUID showId, long endedAtMs, String endReason) {
			this.speedBeforeEnd = this.jdbc.sql("SELECT speed FROM shows WHERE id = :id")
				.param("id", showId)
				.query(Integer.class)
				.single();
			return super.end(showId, endedAtMs, endReason);
		}

	}

}
