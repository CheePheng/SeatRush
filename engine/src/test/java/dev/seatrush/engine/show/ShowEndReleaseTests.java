package dev.seatrush.engine.show;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.payments.PaymentReconciler;
import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.OpenShows;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.ShowSeats;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * At a show's end, "holds still open are released" (ARCHITECTURE.md 6.1). The end releases them before
 * it waits for the show's payments, and leaves a hold whose payment is open to that payment; if the
 * payment is then cancelled (the bank never saw it, so the reconciler voids it), nothing else frees
 * its seat, the sweeper being closed. Added after M4's review: the end now releases again once the
 * payments are settled.
 *
 * <p>Two seats, no bots, a wall clock moved by hand, and a ceiling of 5 s of wall time that ends the
 * show while the visitor holds seat 1. The hold's payment is planted as a {@code 202 bank_error} leaves
 * one the bank never saw ({@code UNKNOWN}), over 30 s old and due, so the reconciler's run voids it.
 * The seat service is a spy that says when the end's first release is done.
 */
@ShowTest
class ShowEndReleaseTests {

	static final ShowSettings SETTINGS = TestSettings.with(Map.ofEntries(Map.entry("hall.rows", 1L),
			Map.entry("hall.seatsPerRow", 2L), Map.entry("queue.doorsOpenAtMs", 500L), Map.entry("bots.count", 0L),
			Map.entry("bots.waitingAtDoors", 0L), Map.entry("limits.showCeilingWallMs", 5_000L)));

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

	@Autowired
	private PaymentReconciler reconciler;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aSeatWhosePaymentIsCancelledWhileTheEndWaitsForPaymentsIsReleased() throws Exception {
		SeatService releasing = Mockito.spy(this.seats);
		CountDownLatch firstRelease = new CountDownLatch(1);
		Mockito.doAnswer((call) -> {
			Object released = call.callRealMethod();
			firstRelease.countDown();
			return released;
		}).when(releasing).releaseOpenHolds(Mockito.any(ShowSeats.class), Mockito.anyInt());
		ShowService shows = new ShowService(releasing, this.payments, this.store, this.check, this.openShows, SETTINGS,
				this.json, this.clock);
		ManualWallClock wall = new ManualWallClock();
		try {
			LiveShow show = shows.create(21, SETTINGS, wall);
			wall.advanceMs(SETTINGS.queue().doorsOpenAtMs());
			LiveShowTests.await(show, (view) -> view.phase().equals("turn"));
			HoldOutcome hold = show.hold(1, false);
			assertThat(hold).isInstanceOf(HoldOutcome.Held.class);
			UUID paymentId = UUID.randomUUID();
			this.jdbc.sql("""
					INSERT INTO payments (id, show_id, buyer_id, hold_id, seat_id, amount_coins, status, timed_out,
					                      created_at_wall_ms, next_check_at)
					VALUES (:id, :showId, :buyerId, :holdId, 1, :amount, 'UNKNOWN', true, :createdAt, 0)""")
				.param("id", paymentId)
				.param("showId", show.id())
				.param("buyerId", show.visitorId())
				.param("holdId", ((HoldOutcome.Held) hold).holdId())
				.param("amount", SETTINGS.priceCoins())
				.param("createdAt", this.clock.millis() - 60_000)
				.update();

			// The ceiling ends the show; its end releases the open holds, and leaves seat 1 to its payment.
			wall.advanceMs(SETTINGS.limits().showCeilingWallMs());
			assertThat(firstRelease.await(30, TimeUnit.SECONDS)).isTrue();
			String seatAfterTheRelease = seat(show);
			// While the end waits for the show's payments, the reconciler voids the one the bank never saw.
			this.jdbc.sql("UPDATE payments SET next_check_at = 0 WHERE id = :id").param("id", paymentId).update();
			String step = this.reconciler.reconcileOnce()
				.stream()
				.filter((done) -> done.paymentId().equals(paymentId))
				.map(PaymentReconciler.Reconciled::step)
				.findFirst()
				.orElse("not leased");
			ShowResult result = show.result().get(60, TimeUnit.SECONDS);
			String seatAfterTheEnd = seat(show);
			String status = this.jdbc.sql("SELECT status FROM payments WHERE id = :id")
				.param("id", paymentId)
				.query(String.class)
				.single();
			System.out.println("end release: seat 1 after the end's first release " + seatAfterTheRelease
					+ "; the reconciler: " + step + ", payment " + status + "; seat 1 after the end " + seatAfterTheEnd
					+ "; result " + result.json());
			assertThat(seatAfterTheRelease).isEqualTo("HELD");
			assertThat(step).isEqualTo("cancelled");
			assertThat(status).isEqualTo("CANCELLED");
			assertThat(result.fields()).containsEntry("endReason", "time_cap").containsEntry("checkComplete", true);
			assertThat(seatAfterTheEnd).isEqualTo("FREE");
		}
		finally {
			shows.destroy();
		}
	}

	/** Seat 1's status. */
	private String seat(LiveShow show) {
		return this.jdbc.sql("SELECT status FROM seats WHERE show_id = :showId AND seat_id = 1")
			.param("showId", show.id())
			.query(String.class)
			.single();
	}

}
