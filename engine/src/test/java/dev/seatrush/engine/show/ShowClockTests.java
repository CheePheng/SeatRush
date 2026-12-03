package dev.seatrush.engine.show;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/** The show clock (ARCHITECTURE.md 6.1): show time, speed changes and waits. */
class ShowClockTests {

	@Test
	void startsAtZeroAndRunsAtWallClockSpeed() {
		ManualWallClock wall = new ManualWallClock();
		wall.advanceMs(5_000);
		ShowClock clock = new ShowClock(wall);
		assertThat(clock.nowMs()).isZero();
		assertThat(clock.speed()).isEqualTo(ShowClock.NORMAL_SPEED);
		wall.advanceMs(1_500);
		assertThat(clock.nowMs()).isEqualTo(1_500);
	}

	@Test
	void fastForwardRunsEightTimesFasterFromTheShowTimeItStartsAt() {
		ManualWallClock wall = new ManualWallClock();
		ShowClock clock = new ShowClock(wall);
		wall.advanceMs(1_000);
		clock.setSpeed(ShowClock.FAST_FORWARD_SPEED);
		assertThat(clock.nowMs()).isEqualTo(1_000);
		wall.advanceMs(1_000);
		assertThat(clock.nowMs()).isEqualTo(9_000);
		clock.setSpeed(ShowClock.NORMAL_SPEED);
		assertThat(clock.nowMs()).isEqualTo(9_000);
		wall.advanceMs(500);
		assertThat(clock.nowMs()).isEqualTo(9_500);
	}

	@Test
	void twoShowsOnOneWallClockKeepTheirOwnTime() {
		ManualWallClock wall = new ManualWallClock();
		ShowClock normal = new ShowClock(wall);
		ShowClock fast = new ShowClock(wall);
		fast.setSpeed(ShowClock.FAST_FORWARD_SPEED);
		wall.advanceMs(10_000);
		assertThat(normal.nowMs()).isEqualTo(10_000);
		assertThat(fast.nowMs()).isEqualTo(80_000);
	}

	@Test
	void onlySpeedsOneAndEightExist() {
		ShowClock clock = new ShowClock(new ManualWallClock());
		assertThatIllegalArgumentException().isThrownBy(() -> clock.setSpeed(2));
		assertThatIllegalArgumentException().isThrownBy(() -> clock.setSpeed(0));
	}

	@Test
	void aWaitEndsOnceShowTimeReachesItsTarget() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		ShowClock clock = new ShowClock(wall);
		AtomicBoolean done = new AtomicBoolean();
		Thread waiter = Thread.ofVirtual().start(() -> {
			try {
				clock.awaitShowTime(5_000);
				done.set(true);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		});
		wall.advanceMs(4_999);
		Thread.sleep(200);
		assertThat(done).as("woke before 5,000 ms of show time").isFalse();
		wall.advanceMs(1);
		assertThat(waiter.join(Duration.ofSeconds(5))).isTrue();
		assertThat(done).isTrue();
	}

	@Test
	void aWaitForAPastTimeReturnsAtOnce() throws Exception {
		ManualWallClock wall = new ManualWallClock();
		ShowClock clock = new ShowClock(wall);
		wall.advanceMs(2_000);
		CompletableFuture<Void> wait = CompletableFuture.runAsync(() -> {
			try {
				clock.awaitShowTime(1_000);
			}
			catch (InterruptedException ex) {
				throw new IllegalStateException(ex);
			}
		});
		wait.get(5, TimeUnit.SECONDS);
	}

	/**
	 * On the system clock: a thread waiting 4 s of show time at normal speed is woken by a switch to
	 * fast-forward and works out its wait again, so it returns after about 0.6 s, not 4 s.
	 */
	@Test
	void aSpeedChangeWakesWaitingThreadsToWorkOutTheirWaitAgain() throws Exception {
		ShowClock clock = new ShowClock(WallClock.system());
		long target = clock.nowMs() + 4_000;
		long started = System.nanoTime();
		Thread waiter = Thread.ofVirtual().start(() -> {
			try {
				clock.awaitShowTime(target);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		});
		Thread.sleep(100);
		clock.setSpeed(ShowClock.FAST_FORWARD_SPEED);
		assertThat(waiter.join(Duration.ofSeconds(10))).isTrue();
		long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
		assertThat(clock.nowMs()).isGreaterThanOrEqualTo(target);
		assertThat(waitedMs).as("wall ms waited").isLessThan(2_000);
	}

	@Test
	void aWaitingThreadCanBeInterrupted() throws Exception {
		ShowClock clock = new ShowClock(new ManualWallClock());
		AtomicBoolean interrupted = new AtomicBoolean();
		Thread waiter = Thread.ofVirtual().start(() -> {
			try {
				clock.awaitShowTime(60_000);
			}
			catch (InterruptedException ex) {
				interrupted.set(true);
			}
		});
		Thread.sleep(100);
		waiter.interrupt();
		assertThat(waiter.join(Duration.ofSeconds(5))).isTrue();
		assertThat(interrupted).isTrue();
	}

}
