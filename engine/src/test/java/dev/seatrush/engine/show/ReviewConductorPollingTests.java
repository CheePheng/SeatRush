package dev.seatrush.engine.show;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.ShowSeats;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of M4. ARCHITECTURE.md 6.1 then said the conductor "looks when the gate's next token or the
 * next arrival is due, and at least every 50 ms of show time", and 6.2 that the seat counts are read
 * "whenever the gate may admit, and at least every 250 ms of show time" (both bounds corrected after
 * M4's third review: a look's own work can make the next one later). When the gate has a token
 * and room under the choosing cap, but the free seats do not outnumber the buyers choosing, the next
 * token is "due" at once: {@code nextLook} returns now + 1 ms, and each of those looks reads the counts
 * from the database again. The conductor then queries the database about once a millisecond of show
 * time for as long as the gate waits for seats: here while one buyer chooses the only seat; in a full
 * show, in the last seconds before the sell-out.
 *
 * <p>The show here: one seat, the visitor and one bot in the waiting room. Whoever is first is admitted
 * at the doors (the bot thinks 4 s; the test leaves the visitor choosing); the other waits, with a
 * token, while 1 free seat does not outnumber 1 buyer choosing. The counts are read through a spy of
 * the seat service, which only counts the calls.
 */
@ShowTest
class ReviewConductorPollingTests {

	static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 1L), Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("bots.count", 1L),
			Map.entry("bots.waitingAtDoors", 1L), Map.entry("bots.thinkMinMs", 4_000L),
			Map.entry("bots.thinkMaxMs", 4_000L), Map.entry("bots.stagedPaymentsPer100", 0L)));

	@Autowired
	private SeatService seats;

	@Autowired
	private PaymentService payments;

	@Autowired
	private ShowStore store;

	@Autowired
	private ShowCheck check;

	@Autowired
	private OpenShows openShows;

	@Autowired
	private JsonMapper json;

	@Autowired
	private Clock clock;

	@Test
	void whileTheGateWaitsForSeatsTheConductorDoesNotReadTheCountsEveryMillisecond() throws Exception {
		SeatService counting = Mockito.spy(this.seats);
		LongAdder countReads = new LongAdder();
		Mockito.doAnswer((call) -> {
			countReads.increment();
			return call.callRealMethod();
		}).when(counting).counts(Mockito.any(ShowSeats.class), Mockito.anyLong());
		ShowService shows = new ShowService(counting, this.payments, this.store, this.check, this.openShows, SETTINGS,
				this.json, this.clock);
		try {
			LiveShow show = shows.create(3, SETTINGS, WallClock.system());
			long doors = SETTINGS.queue().doorsOpenAtMs();
			// The first buyer was admitted at the doors, and the gate's token came back 84 ms later.
			show.clock().awaitShowTime(doors + 500);
			BuyerView before = show.view(show.visitorId());
			long reads0 = countReads.sum();
			long show0 = show.clock().nowMs();
			Thread.sleep(2_000);
			long reads = countReads.sum() - reads0;
			long showMs = show.clock().nowMs() - show0;
			BuyerView after = show.view(show.visitorId());
			System.out.println("review, conductor polling: the visitor " + before.phase() + " then " + after.phase()
					+ ", waiting " + after.waiting() + ", choosing " + after.choosing() + ", seats free " + after.seatsFree()
					+ "; " + reads + " reads of the seat counts in " + showMs + " ms of show time ("
					+ (reads * 1000 / Math.max(1, showMs)) + " a second); at one look every " + LiveShow.TICK_MS
					+ " ms that would be " + (showMs / LiveShow.TICK_MS));
			// The gate waits for seats, with a token: one buyer choosing the only seat, one waiting.
			assertThat(after.waiting()).isEqualTo(1);
			assertThat(after.choosing()).isEqualTo(1);
			assertThat(after.seatsFree()).isEqualTo(1);
			// At most one read per look, and here at most one look per 50 ms of show time; doubled, for slack.
			assertThat(reads).isLessThanOrEqualTo(2 * showMs / LiveShow.TICK_MS);
		}
		finally {
			shows.destroy();
		}
	}

}
