package dev.seatrush.engine.queue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowSettings;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.within;

/**
 * The fair queue and its gate (ARCHITECTURE.md 6.2): the waiting room's shuffle spreads the
 * visitor's place evenly (chi-squared over 10,000 shuffles from a fixed master seed); the gate admits
 * in queue order, at most 12 a second of show time; a fast-forward keeps the order.
 */
class ShowQueueTests {

	/** Fixed, so the run can be repeated exactly; printed with the result. */
	static final long MASTER_SEED = 20261204L;

	static final int SHUFFLES = 10_000;

	static final ShowSettings SETTINGS = ShowSettings.standard();

	/**
	 * The visitor's place after the doors open, over 10,000 shows: each show's shuffle is the one the
	 * engine runs, from its own seed (the first stream split from the show's seed, as
	 * {@code LiveShow} does), with the visitor first into the waiting room and the 360 bots after.
	 * Every one of the 361 places should be as likely as any other: chi-squared, 360 degrees of
	 * freedom, p above 0.01.
	 */
	@Test
	void theVisitorsPlaceIsSpreadEvenlyOverTenThousandShuffles() {
		int room = SETTINGS.bots().waitingAtDoors() + 1;
		long[] counts = new long[room + 1];
		SplittableRandom seeds = new SplittableRandom(MASTER_SEED);
		for (int i = 0; i < SHUFFLES; i++) {
			long showSeed = seeds.nextLong();
			ShowQueue<Integer> queue = queue();
			// 0 is the visitor, as in LiveShow: first into the waiting room.
			for (int buyer = 0; buyer < room; buyer++) {
				queue.enterWaitingRoom(buyer);
			}
			SplittableRandom shuffle = new SplittableRandom(showSeed).split();
			int place = queue.openDoors(shuffle)
				.stream()
				.filter((placed) -> placed.buyer() == 0)
				.findFirst()
				.orElseThrow()
				.place();
			counts[place]++;
		}
		double expected = (double) SHUFFLES / room;
		double chiSquared = 0;
		long min = Long.MAX_VALUE;
		long max = 0;
		for (int place = 1; place <= room; place++) {
			chiSquared += (counts[place] - expected) * (counts[place] - expected) / expected;
			min = Math.min(min, counts[place]);
			max = Math.max(max, counts[place]);
		}
		int degreesOfFreedom = room - 1;
		double p = ChiSquared.pValue(chiSquared, degreesOfFreedom);
		System.out.printf("shuffle: master seed %d, %d shuffles of %d buyers; the visitor's place: chi-squared %.2f, "
				+ "%d degrees of freedom, p = %.4f; each place %d to %d times (expected %.2f)%n", MASTER_SEED, SHUFFLES,
				room, chiSquared, degreesOfFreedom, p, min, max, expected);
		assertThat(counts[0]).isZero();
		assertThat(p).isGreaterThan(0.01);
	}

	/** The p-value is right where it can be worked out by hand, and near the middle of the distribution. */
	@Test
	void theChiSquaredPValueIsRight() {
		// Two degrees of freedom: P(X >= x) = exp(-x / 2).
		assertThat(ChiSquared.pValue(2, 2)).isCloseTo(Math.exp(-1), within(1e-12));
		assertThat(ChiSquared.pValue(9.21, 2)).isCloseTo(Math.exp(-9.21 / 2), within(1e-12));
		// One degree of freedom: P(X >= 3.841459) = 0.05.
		assertThat(ChiSquared.pValue(3.841459, 1)).isCloseTo(0.05, within(1e-6));
		// 360 degrees of freedom: the median is about 359.3, and the 1% critical value about 425.35
		// (both from the Wilson-Hilferty approximation, worked out by hand).
		assertThat(ChiSquared.pValue(360, 360)).isCloseTo(0.49, within(0.01));
		assertThat(ChiSquared.pValue(425.35, 360)).isCloseTo(0.01, within(0.001));
	}

	/** The gate lets the head of the queue in first, every time: admission order is queue order. */
	@Test
	void admissionOrderIsQueueOrder() {
		ShowQueue<Integer> queue = queue();
		for (int buyer = 0; buyer < 361; buyer++) {
			queue.enterWaitingRoom(buyer);
		}
		List<ShowQueue.Placed<Integer>> placed = new ArrayList<>(queue.openDoors(new SplittableRandom(7).split()));
		List<ShowQueue.Admission<Integer>> admissions = new ArrayList<>();
		long doors = SETTINGS.queue().doorsOpenAtMs();
		int nextArrival = 361;
		for (long now = doors; now < doors + 60_000; now += 10) {
			if (now % 100 == 0 && nextArrival < 600) {
				placed.add(queue.arrive(nextArrival++));
			}
			ShowQueue.Admission<Integer> admission = queue.admit(now, 0, () -> 1_000);
			if (admission != null) {
				admissions.add(admission);
			}
		}
		assertThat(admissions).hasSizeGreaterThan(500);
		for (int i = 0; i < admissions.size(); i++) {
			ShowQueue.Admission<Integer> admission = admissions.get(i);
			assertThat(admission.sequence()).isEqualTo(i + 1);
			assertThat(admission.place()).isEqualTo(i + 1);
			assertThat(admission.buyer()).isEqualTo(placed.get(i).buyer());
		}
		// At most 12 in any second of show time.
		for (int i = 12; i < admissions.size(); i++) {
			assertThat(admissions.get(i).atMs() - admissions.get(i - 12).atMs()).isGreaterThanOrEqualTo(1_000);
		}
		System.out.println("gate: " + admissions.size() + " admissions in place order; the 12th after any admission came "
				+ "at least 1 s of show time later");
	}

	/** The gate holds back while the choosing cap is reached, or while seats do not outnumber those choosing. */
	@Test
	void theGateWaitsForTheChoosingCapAndForFreeSeats() {
		ShowQueue<Integer> queue = queue();
		queue.enterWaitingRoom(1);
		queue.enterWaitingRoom(2);
		queue.openDoors(new SplittableRandom(1));
		long doors = SETTINGS.queue().doorsOpenAtMs();
		assertThat(queue.admit(doors, 40, () -> 1_000)).as("40 choosing").isNull();
		assertThat(queue.admit(doors, 3, () -> 3)).as("3 free seats, 3 choosing").isNull();
		assertThat(queue.admit(doors, 3, () -> 4)).as("4 free seats, 3 choosing").isNotNull();
		assertThat(queue.admit(doors, 0, () -> 100)).as("no token yet").isNull();
		assertThat(queue.nextTokenAtMs(doors)).isEqualTo(doors + 84);
		assertThat(queue.admit(doors + 84, 0, () -> 100)).isNotNull();
	}

	/**
	 * The gate admits 12 a second, not fewer (added after M4's third review: the other tests bound the
	 * rate from above only, so a gate that moved each next token on from its admission, which at whole
	 * milliseconds is 84 ms apart, 11.9 a second, passed them). A conductor that looks whenever the next
	 * token is due, at whole milliseconds, as {@code LiveShow} does: from the doors, admissions 84, 83 and
	 * 83 ms apart, the k-th at the doors plus k twelfths of a second rounded up (an admission under a
	 * millisecond after its token's due time moves the next token on from that due time); after the gate
	 * waited 2 s for seats, the first admission whenever it comes, and the next ones at the same rate from
	 * it.
	 */
	@Test
	void theGateAdmitsTwelveASecondFromItsTokensDueTimes() {
		ShowQueue<Integer> queue = queue();
		for (int buyer = 0; buyer < 100; buyer++) {
			queue.enterWaitingRoom(buyer);
		}
		queue.openDoors(new SplittableRandom(1));
		long doors = SETTINGS.queue().doorsOpenAtMs();
		List<Long> fromTheDoors = admitUntil(queue, doors, doors + 3_000);
		for (long now = doors + 3_000; now < doors + 5_000; now += 50) {
			assertThat(queue.admit(now, 5, () -> 5)).as("seats do not outnumber the buyers choosing").isNull();
		}
		long seatsFree = doors + 5_010;
		List<Long> afterTheWait = admitUntil(queue, seatsFree, seatsFree + 3_000);
		System.out.println("gate rate: from the doors " + fromTheDoors.subList(0, 7) + " ...; after a wait for seats "
				+ afterTheWait.subList(0, 7) + " ...; " + fromTheDoors.size() + " and " + afterTheWait.size()
				+ " admissions in 3 s of show time");
		assertThat(fromTheDoors).hasSize(36).isEqualTo(twelveASecond(doors, 36));
		assertThat(afterTheWait).hasSize(36).isEqualTo(twelveASecond(seatsFree, 36));
	}

	/** Admits from {@code fromMs} until {@code untilMs}, looking whenever the gate's next token is due. */
	private static List<Long> admitUntil(ShowQueue<Integer> queue, long fromMs, long untilMs) {
		List<Long> admittedAt = new ArrayList<>();
		long now = fromMs;
		while (now < untilMs) {
			if (queue.admit(now, 0, () -> 1_000) != null) {
				admittedAt.add(now);
			}
			now = Math.max(now + 1, queue.nextTokenAtMs(now));
		}
		return admittedAt;
	}

	/** {@code count} show times, 12 a second from {@code startMs}: the k-th at k twelfths of a second, rounded up. */
	private static List<Long> twelveASecond(long startMs, int count) {
		List<Long> times = new ArrayList<>();
		for (int k = 0; k < count; k++) {
			times.add(startMs + Math.ceilDiv(k * 1_000L, 12));
		}
		return times;
	}

	/** One place per buyer, and nobody re-enters. */
	@Test
	void nobodyGetsASecondPlace() {
		ShowQueue<Integer> queue = queue();
		queue.enterWaitingRoom(1);
		queue.openDoors(new SplittableRandom(1));
		assertThatIllegalArgumentException().isThrownBy(() -> queue.arrive(1));
		assertThat(queue.admit(SETTINGS.queue().doorsOpenAtMs(), 0, () -> 10)).isNotNull();
		assertThatIllegalArgumentException().isThrownBy(() -> queue.arrive(1));
	}

	/**
	 * A fast-forward changes how fast show time passes, not the queue: the same queue run twice by a
	 * conductor that looks at the queue when the gate's next token or the next arrival is due, as
	 * the show's conductor does, once at normal speed and once fast-forwarded 8 times from its first
	 * second, admits the same buyers in the same order, with the same places, sequence numbers and
	 * show times, each at least 1/12 s of show time after the one before. Only the wall time differs.
	 */
	@Test
	void aFastForwardKeepsTheOrder() {
		List<ShowQueue.Admission<Integer>> normal = runQueue(false);
		List<ShowQueue.Admission<Integer>> fast = runQueue(true);
		assertThat(fast).hasSameSizeAs(normal).hasSizeGreaterThan(100);
		for (int i = 0; i < normal.size(); i++) {
			assertThat(fast.get(i).buyer()).isEqualTo(normal.get(i).buyer());
			assertThat(fast.get(i).place()).isEqualTo(normal.get(i).place()).isEqualTo(i + 1);
			assertThat(fast.get(i).sequence()).isEqualTo(i + 1);
			assertThat(fast.get(i).atMs()).isEqualTo(normal.get(i).atMs());
		}
		for (List<ShowQueue.Admission<Integer>> run : List.of(normal, fast)) {
			for (int i = 1; i < run.size(); i++) {
				assertThat(run.get(i).atMs() - run.get(i - 1).atMs()).isGreaterThanOrEqualTo(83);
			}
		}
		System.out.println("fast-forward: " + normal.size() + " admissions at normal speed and fast-forwarded 8 times, "
				+ "the same buyers in the same order at the same show times (the last at " + normal.getLast().atMs()
				+ " ms); wall time " + WALL_MS[0] + " ms and " + WALL_MS[1] + " ms");
	}

	/** The wall time each run took, for the printout. */
	private static final long[] WALL_MS = new long[2];

	/** Admissions over 30 s of show time, with arrivals every 100 ms of show time. */
	private static List<ShowQueue.Admission<Integer>> runQueue(boolean fastForward) {
		ManualWallClock wall = new ManualWallClock();
		ShowClock clock = new ShowClock(wall);
		ShowQueue<Integer> queue = queue();
		for (int buyer = 0; buyer < 361; buyer++) {
			queue.enterWaitingRoom(buyer);
		}
		long doors = SETTINGS.queue().doorsOpenAtMs();
		wall.advanceMs(doors);
		queue.openDoors(new SplittableRandom(42).split());
		List<ShowQueue.Admission<Integer>> admissions = new ArrayList<>();
		int nextArrival = 361;
		long nextArrivalAt = doors + 100;
		while (clock.nowMs() < doors + 30_000) {
			long now = clock.nowMs();
			if (fastForward && now >= doors + 1_000 && clock.speed() == ShowClock.NORMAL_SPEED) {
				clock.setSpeed(ShowClock.FAST_FORWARD_SPEED);
			}
			while (nextArrivalAt <= now) {
				queue.arrive(nextArrival++);
				nextArrivalAt += 100;
			}
			ShowQueue.Admission<Integer> admission = queue.admit(now, 0, () -> 1_000);
			if (admission != null) {
				admissions.add(admission);
			}
			// Wait, on the show clock, for the next token or the next arrival.
			long next = Math.max(now + 1, Math.min(queue.nextTokenAtMs(now), nextArrivalAt));
			wall.advance(Duration.ofNanos(Math.ceilDiv((next - now) * 1_000_000L, clock.speed())));
		}
		WALL_MS[fastForward ? 1 : 0] = wall.nanos() / 1_000_000;
		return admissions;
	}

	private static ShowQueue<Integer> queue() {
		ShowSettings.Queue settings = SETTINGS.queue();
		return new ShowQueue<>(settings.doorsOpenAtMs(), settings.gateRatePerSec(), settings.choosingCap(),
				settings.estimateWindowMs(), settings.estimateMinHistoryMs());
	}

}
