package dev.seatrush.engine.seats;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of M2: the sweeper "catches and logs its own exceptions, so a failed sweep is simply
 * repeated a second later" (ARCHITECTURE.md 6.3). It catches {@code RuntimeException} only, so a sweep
 * that fails with an {@code Error} (a class that fails to initialize, or a feature a native image
 * lacks) ends the sweeper's thread, and the show is never swept again.
 */
class ReviewSeatSweeperTests {

	private final ManualWallClock wall = new ManualWallClock();

	private final ShowSeats show = new ShowSeats(UUID.randomUUID(), new Hall(1, 4), new ShowClock(this.wall),
			SeatSettings.STANDARD);

	@Test
	void aSweepThatFailsWithAnErrorIsRepeatedASecondLater() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		try (SeatSweeper sweeper = SeatSweeper.start(this.show, (show) -> {
			if (calls.incrementAndGet() == 1) {
				throw new ExceptionInInitializerError("a class the sweep uses failed to initialize");
			}
			return List.of();
		})) {
			this.wall.advanceMs(1_000);
			awaitCondition(() -> calls.get() == 1);
			this.wall.advanceMs(1_000);
			awaitCondition(() -> calls.get() == 2 || waitedTwoSeconds());
			assertThat(calls.get()).as("sweeps tried after the failed one").isEqualTo(2);
			assertThat(sweeper.sweeps()).isEqualTo(1);
		}
	}

	private long waitedSince = System.nanoTime();

	private boolean waitedTwoSeconds() {
		return System.nanoTime() - this.waitedSince > Duration.ofSeconds(2).toNanos();
	}

	private void awaitCondition(BooleanSupplier condition) throws InterruptedException {
		this.waitedSince = System.nanoTime();
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Not reached within 10 s");
			}
			Thread.sleep(5);
		}
	}

}
