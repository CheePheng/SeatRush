package dev.seatrush.engine.seats;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The sweeper's timing and its handling of failures, with a stand-in sweep and a clock moved by
 * hand. {@code TwoShowsTests} runs real sweepers on PostgreSQL.
 */
class SeatSweeperTests {

	private final ManualWallClock wall = new ManualWallClock();

	private final ShowClock clock = new ShowClock(this.wall);

	private final ShowSeats show = new ShowSeats(UUID.randomUUID(), new Hall(1, 4), this.clock, SeatSettings.STANDARD);

	@Test
	void sweepsOnceForEachSecondOfShowTime() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		try (SeatSweeper sweeper = SeatSweeper.start(this.show, (show) -> {
			calls.incrementAndGet();
			return List.of();
		})) {
			this.wall.advanceMs(999);
			assertStill(() -> calls.get() == 0);
			this.wall.advanceMs(1);
			await(() -> sweeper.sweeps() == 1);
			assertThat(sweeper.lastSweepAtMs()).isEqualTo(1_000);
			this.wall.advanceMs(1_000);
			await(() -> sweeper.sweeps() == 2);
			// A jump of ten seconds is one sweep at the new time, not ten.
			this.wall.advanceMs(10_000);
			await(() -> sweeper.sweeps() == 3);
			assertStill(() -> calls.get() == 3);
			assertThat(sweeper.lastSweepAtMs()).isEqualTo(12_000);
		}
	}

	@Test
	void whileTheShowFastForwardsItSweepsEightTimesAsOftenInWallTime() throws Exception {
		try (SeatSweeper sweeper = SeatSweeper.start(this.show, (show) -> List.of())) {
			this.clock.setSpeed(ShowClock.FAST_FORWARD_SPEED);
			this.wall.advanceMs(125);
			await(() -> sweeper.sweeps() == 1);
			this.wall.advanceMs(125);
			await(() -> sweeper.sweeps() == 2);
		}
	}

	@Test
	void aFailedSweepIsCaughtLoggedAndRepeatedASecondLater() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		try (SeatSweeper sweeper = SeatSweeper.start(this.show, (show) -> {
			if (calls.incrementAndGet() == 1) {
				throw new IllegalStateException("The database went away");
			}
			return List.of(1);
		})) {
			this.wall.advanceMs(1_000);
			await(() -> sweeper.failures() == 1);
			assertThat(sweeper.sweeps()).isZero();
			this.wall.advanceMs(1_000);
			await(() -> sweeper.sweeps() == 1);
			assertThat(sweeper.failures()).isEqualTo(1);
			assertThat(sweeper.lastSweepAtMs()).isEqualTo(2_000);
		}
	}

	/**
	 * An Error from a sweep (a class that fails to initialize, a feature a native image lacks, a
	 * lack of memory) is caught, counted and logged like an exception, and the next sweep runs a
	 * second later: only {@link SeatSweeper#close} ends the sweeper. Before the review of M2, the
	 * Error ended the thread and the show was never swept again ({@code ReviewSeatSweeperTests}).
	 */
	@Test
	void aSweepThatFailsWithAnErrorIsCountedAndRepeatedASecondLater() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		try (SeatSweeper sweeper = SeatSweeper.start(this.show, (show) -> {
			if (calls.incrementAndGet() == 1) {
				throw new NoClassDefFoundError("planted: a class the sweep uses");
			}
			return List.of(1);
		})) {
			this.wall.advanceMs(1_000);
			await(() -> sweeper.failures() == 1);
			assertThat(sweeper.sweeps()).isZero();
			this.wall.advanceMs(1_000);
			await(() -> sweeper.sweeps() == 1);
			assertThat(sweeper.failures()).isEqualTo(1);
			assertThat(sweeper.lastSweepAtMs()).isEqualTo(2_000);
		}
	}

	@Test
	void closingStopsTheThread() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		SeatSweeper sweeper = SeatSweeper.start(this.show, (show) -> {
			calls.incrementAndGet();
			return List.of();
		});
		this.wall.advanceMs(1_000);
		await(() -> calls.get() == 1);
		sweeper.close();
		this.wall.advanceMs(5_000);
		assertStill(() -> calls.get() == 1);
	}

	/**
	 * Closing waits for a sweep in progress and does not interrupt it: on a virtual thread, an
	 * interrupt would close the socket of the sweep's database connection.
	 */
	@Test
	void closingLetsASweepInProgressFinishWithoutInterruptingIt() throws Exception {
		CountDownLatch sweeping = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		AtomicBoolean interrupted = new AtomicBoolean();
		SeatSweeper sweeper = SeatSweeper.start(this.show, (show) -> {
			sweeping.countDown();
			try {
				finish.await();
			}
			catch (InterruptedException ex) {
				interrupted.set(true);
			}
			interrupted.compareAndSet(false, Thread.currentThread().isInterrupted());
			return List.of();
		});
		this.wall.advanceMs(1_000);
		assertThat(sweeping.await(10, TimeUnit.SECONDS)).isTrue();
		CompletableFuture<Void> closing = CompletableFuture.runAsync(sweeper::close);
		Thread.sleep(200);
		assertThat(closing).isNotDone();
		finish.countDown();
		closing.get(10, TimeUnit.SECONDS);
		assertThat(interrupted).isFalse();
		assertThat(sweeper.sweeps()).isEqualTo(1);
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Not reached within 10 s");
			}
			Thread.sleep(5);
		}
	}

	/** Gives the sweeper time to do something it should not, then checks it did not. */
	private static void assertStill(BooleanSupplier condition) throws InterruptedException {
		Thread.sleep(200);
		assertThat(condition.getAsBoolean()).isTrue();
	}

}
