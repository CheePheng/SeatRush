package dev.seatrush.engine.queue;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import dev.seatrush.engine.show.ShowSettings;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Second review of M4. D17: "The gate admits at most 12 buyers a second (show time)", and
 * {@code ShowQueueTests} checks "At most 12 in any second of show time", but only on a queue whose
 * gate never waits (free seats always, nobody choosing), so its token never fills up. The gate's
 * bucket holds one token plus a millisecond's worth (6.2, as built). After the gate has waited (for
 * seats, or for the choosing cap), as it does in every sold-out show, the bucket is full, and a
 * conductor that looks whenever the next token is due, as {@code LiveShow.nextLook} does, admits 13
 * buyers within 999 ms of show time.
 */
class ReviewGateRateTests {

	@Test
	void afterTheGateHasWaitedItStillAdmitsAtMostTwelveInAnySecond() {
		ShowSettings.Queue settings = ShowSettings.standard().queue();
		ShowQueue<Integer> queue = new ShowQueue<>(settings.doorsOpenAtMs(), settings.gateRatePerSec(),
				settings.choosingCap(), settings.estimateWindowMs(), settings.estimateMinHistoryMs());
		for (int buyer = 0; buyer < 100; buyer++) {
			queue.enterWaitingRoom(buyer);
		}
		queue.openDoors(new SplittableRandom(1));
		long doors = settings.doorsOpenAtMs();
		// The gate waits 2 s for seats: free seats do not outnumber the 5 buyers choosing.
		for (long now = doors; now <= doors + 2_000; now += 50) {
			assertThat(queue.admit(now, 5, () -> 5)).isNull();
		}
		// Seats free up; from then on the conductor looks whenever the gate's next token is due.
		List<Long> admittedAt = new ArrayList<>();
		long now = doors + 2_000;
		while (admittedAt.size() < 40) {
			if (queue.admit(now, 0, () -> 1_000) != null) {
				admittedAt.add(now);
			}
			now = Math.max(now + 1, queue.nextTokenAtMs(now));
		}
		int most = 0;
		long mostFrom = 0;
		for (int i = 0; i < admittedAt.size(); i++) {
			int j = i;
			while (j < admittedAt.size() && admittedAt.get(j) < admittedAt.get(i) + 1_000) {
				j++;
			}
			if (j - i > most) {
				most = j - i;
				mostFrom = admittedAt.get(i);
			}
		}
		System.out.println("review 2 of M4, gate rate after a wait: admissions at " + admittedAt.subList(0, 14)
				+ " ...; at most " + most + " in one second of show time (from " + mostFrom + " ms)");
		assertThat(most).as("admissions in one second of show time").isLessThanOrEqualTo(12);
	}

}
