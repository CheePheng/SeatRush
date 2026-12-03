package dev.seatrush.engine.show;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import dev.seatrush.engine.seats.HoldOutcome;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of M4. ARCHITECTURE.md 6.2 (as built) says each admission is written "in a short write of
 * its own, one buyer row, and only then is the buyer let go, so the buyer's own holds and payments,
 * whose foreign keys lock that row, come after it", and {@code ShowStore} that "the buyer it admits
 * has not acted yet, so nothing of theirs holds a lock on that row". That holds for the bots, whose
 * thread waits for {@code admitted}, but not for the visitor: {@code LiveShow.admit} moves the visitor
 * to {@code turn} under the show's lock, before the write, and {@code hold} lets a visitor in
 * {@code turn} act at once.
 *
 * <p>Here a test transaction keeps {@code FOR NO KEY UPDATE} on the visitor's row (standing for
 * anything that delays the conductor's write: a wait for a pooled connection, a descheduled virtual
 * thread). The admission's update, which changes {@code admission_seq} and so needs {@code FOR
 * UPDATE}, waits for it; a hold's foreign-key check ({@code FOR KEY SHARE}) does not. The visitor, second
 * in the queue behind one bot, is admitted 84 ms after the doors.
 *
 * <p>Changed with M4's fix (TASKS.md, "Review of M4"), which makes the visitor's hold wait for their
 * admission's write. As the review wrote it, the test asked for the hold itself, on the thread that
 * kept the lock the write waits for, and let the lock go only once the hold had returned; a hold that
 * waits for the write would then have waited for the test, for ever. Now the hold runs on a thread of
 * its own: while the test keeps the lock, the hold must not return and seat 2 must stay free; then
 * the test lets the write go, and the hold returns once the write has committed.
 */
@ShowTest
class ReviewVisitorBeforeAdmissionWriteTests {

	static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 3L), Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("bots.count", 1L),
			Map.entry("bots.waitingAtDoors", 1L), Map.entry("bots.thinkMinMs", 60_000L),
			Map.entry("bots.thinkMaxMs", 60_000L), Map.entry("bots.stagedPaymentsPer100", 0L)));

	@Autowired
	private ShowService shows;

	@Autowired
	private DataSource dataSource;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void theVisitorActsOnlyAfterTheirAdmissionIsWritten() throws Exception {
		// A seed whose shuffle puts the bot first and the visitor second (LiveShow's first split stream).
		long seed = 1;
		while (new SplittableRandom(seed).split().nextInt(2) != 0) {
			seed++;
		}
		ManualWallClock wall = new ManualWallClock();
		LiveShow show = this.shows.create(seed, SETTINGS, wall);
		HoldOutcome hold = null;
		boolean returnedWhileTheWriteWaited = false;
		int admissionAtHold = 0;
		String seatWhileTheWriteWaited = null;
		try {
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			awaitTrue(() -> place(show) > 0 && admittedBots(show) == 1);
			assertThat(place(show)).isEqualTo(2);
			CompletableFuture<HoldOutcome> asked = new CompletableFuture<>();
			try (Connection lock = this.dataSource.getConnection()) {
				lock.setAutoCommit(false);
				try (PreparedStatement select = lock
					.prepareStatement("SELECT 1 FROM buyers WHERE show_id = ? AND id = ? FOR NO KEY UPDATE")) {
					select.setObject(1, show.id());
					select.setObject(2, show.visitorId());
					try (ResultSet rows = select.executeQuery()) {
						assertThat(rows.next()).isTrue();
					}
				}
				// The gate's next token, 84 ms after the doors: the visitor's admission.
				wall.advanceMs(50);
				Thread.sleep(30);
				wall.advanceMs(50);
				awaitTrue(() -> show.view(show.visitorId()).phase().equals("turn"));
				// The visitor asks for seat 2 while their admission's write waits for this lock.
				Thread.ofVirtual().start(() -> {
					try {
						asked.complete(show.hold(2, false));
					}
					catch (Throwable ex) {
						asked.completeExceptionally(ex);
					}
				});
				// A hold that does not wait for the write commits within a second; this one must not.
				try {
					hold = asked.get(1, TimeUnit.SECONDS);
					returnedWhileTheWriteWaited = true;
					admissionAtHold = admission(show);
				}
				catch (TimeoutException ex) {
					// Still waiting for the admission's write, as it should.
				}
				seatWhileTheWriteWaited = this.jdbc
					.sql("SELECT status || coalesce(' by ' || held_by, '') FROM seats WHERE show_id = :showId AND seat_id = 2")
					.param("showId", show.id())
					.query(String.class)
					.single();
				lock.commit();
			}
			if (!returnedWhileTheWriteWaited) {
				hold = asked.get(10, TimeUnit.SECONDS);
				admissionAtHold = admission(show);
			}
			awaitTrue(() -> admission(show) > 0);
			System.out.println("review, visitor before the admission's write: the visitor's hold " + hold
					+ (returnedWhileTheWriteWaited ? " returned while" : " waited while") + " their admission's write waited"
					+ " (seat 2 then: " + seatWhileTheWriteWaited + "; the visitor is " + show.visitorId()
					+ "); their admission_seq when the hold returned: "
					+ ((admissionAtHold < 0) ? "NULL" : admissionAtHold) + "; written: " + admission(show));
			if (hold instanceof HoldOutcome.Held held) {
				show.release(held.holdId());
			}
		}
		finally {
			wall.advanceMs(200_000);
			try {
				show.result().get(60, TimeUnit.SECONDS);
			}
			catch (Exception ex) {
				System.out.println("review, visitor before the admission's write: the show did not end cleanly: " + ex);
			}
		}
		assertThat(hold).isInstanceOf(HoldOutcome.Held.class);
		// Let go only after the write: no hold of the visitor's can commit before their admission does.
		assertThat(returnedWhileTheWriteWaited).as("the visitor's hold returned while their admission's write waited")
			.isFalse();
		assertThat(seatWhileTheWriteWaited).as("seat 2 while the visitor's admission's write waited").isEqualTo("FREE");
		assertThat(admissionAtHold).as("the visitor's admission_seq when their hold returned (-1: NULL)").isPositive();
	}

	/** The visitor's place, -1 while it has none. */
	private int place(LiveShow show) {
		return this.jdbc.sql("SELECT coalesce(place, -1) FROM buyers WHERE show_id = :showId AND id = :id")
			.param("showId", show.id())
			.param("id", show.visitorId())
			.query(Integer.class)
			.single();
	}

	/** The visitor's admission_seq, -1 while it is NULL. */
	private int admission(LiveShow show) {
		return this.jdbc.sql("SELECT coalesce(admission_seq, -1) FROM buyers WHERE show_id = :showId AND id = :id")
			.param("showId", show.id())
			.param("id", show.visitorId())
			.query(Integer.class)
			.single();
	}

	private long admittedBots(LiveShow show) {
		return this.jdbc.sql("SELECT count(*) FROM buyers WHERE show_id = :showId AND kind = 'BOT' AND admission_seq IS NOT NULL")
			.param("showId", show.id())
			.query(Long.class)
			.single();
	}

	private static void awaitTrue(BooleanSupplier until) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (!until.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Never happened");
			}
			Thread.sleep(10);
		}
	}

}
