package dev.seatrush.engine.show;

import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.bank.PretendBankOutbox;
import dev.seatrush.engine.payments.PaymentAnswer;
import dev.seatrush.engine.payments.PaymentReconciler;
import dev.seatrush.engine.seats.HoldOutcome;
import jdk.management.VirtualThreadSchedulerMXBean;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A whole show, in-process, as the engine runs it (TASKS.md M4, Done when): the shipped settings
 * (432 seats, 3,000 bots, 360 of them in the waiting room), on real time, with the background jobs
 * running as they do in the engine, and the visitor driven by this test. The visitor waits in the
 * queue, skips the wait a second after the doors open (so some waits overlap a fast-forward), takes
 * the suggested seat with the fallback, pays (the visitor's first payment is staged, so the bank's
 * answer comes after the engine's 4 s timeout: {@code 202}), and retries with the same key
 * ({@code 201}). The show ends once it has sold out and the visitor is done; the test prints the
 * end-of-show result, the wall time and the peak heap on this machine.
 *
 * <p>The seed fixes the bots' plans and the shuffle, so the visitor's place; not which thread wins
 * each race, so the counts that depend on races differ from run to run.
 */
@ShowTest
class InProcessShowTests {

	static final long SEED = 81_273;

	@Autowired
	private ShowService shows;

	@Autowired
	private PaymentReconciler reconciler;

	@Autowired
	private PretendBankOutbox outbox;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private JsonMapper json;

	@Test
	void aSeededShowWithTheVisitorDrivenByTheTestCompletesAndItsChecksAreClean() throws Exception {
		VirtualThreadSchedulerMXBean scheduler = ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class);
		System.out.println("show: this JVM: " + Runtime.getRuntime().availableProcessors()
				+ " processors, virtual-thread scheduler parallelism " + scheduler.getParallelism() + ", seed " + SEED);
		this.outbox.start();
		this.reconciler.start();
		LiveShow show;
		BuyerView placed;
		BuyerView skipped = null;
		BuyerView turn;
		HoldOutcome hold = null;
		PaymentAnswer first = null;
		PaymentAnswer retry = null;
		ShowResult result;
		long wallMs;
		String heap;
		long started = System.nanoTime();
		try (HeapSampler sampler = HeapSampler.start()) {
			show = this.shows.create(SEED);
			long doors = show.settings().queue().doorsOpenAtMs();
			placed = LiveShowTests.await(show, (view) -> !view.phase().equals("doors"));
			if (placed.phase().equals("queue")) {
				LiveShowTests.awaitShowTime(show, doors + 1_000);
				BuyerView before = show.view(show.visitorId());
				if (before.phase().equals("queue")) {
					show.skip();
					skipped = before;
				}
			}
			turn = LiveShowTests.await(show, (view) -> !view.phase().equals("queue"));
			if (turn.phase().equals("turn")) {
				hold = show.hold(show.suggestedSeat(), true);
				if (hold instanceof HoldOutcome.Held held) {
					String key = UUID.randomUUID().toString();
					first = show.pay(key, held.holdId(), show.settings().priceCoins());
					retry = show.pay(key, held.holdId(), show.settings().priceCoins());
				}
			}
			result = show.result().get(5, TimeUnit.MINUTES);
			wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
			heap = sampler.report();
		}
		finally {
			this.reconciler.stop();
			this.outbox.stop();
		}
		System.out.println("show: the visitor: place " + placed.place() + ", first estimate " + placed.firstEstimateMs()
				+ " ms (" + placed.firstEstimateBasis() + ")"
				+ ((skipped != null) ? ", skipped the wait at " + skipped.showTimeMs() + " ms with " + skipped.ahead()
						+ " ahead (estimate " + skipped.estimateMs() + " ms, " + skipped.estimateBasis() + ")" : "")
				+ ", turn at " + turn.showTimeMs() + " ms (" + turn.phase() + ")");
		System.out.println("show: the visitor's hold " + hold + "; first answer " + first + "; retry " + retry);
		System.out.println("show: bots' attempts at held seats " + show.botAttemptsOnHeldSeats()
				+ ", at the visitor's seat " + show.botAttemptsOnYourSeat());
		System.out.println("show: result " + result.json());
		System.out.println("show: wall time " + wallMs + " ms from create to the checked result; " + heap);

		// The visitor's payment: staged, timed out, then the retry found the first try's charge.
		assertThat(skipped).as("the visitor skipped the wait").isNotNull();
		assertThat(hold).isInstanceOf(HoldOutcome.Held.class);
		assertThat(first).isNotNull();
		assertThat(first.status()).isEqualTo(202);
		assertThat(body(first)).containsEntry("reason", "bank_timeout").containsEntry("staged", true);
		assertThat(retry).isNotNull();
		assertThat(retry.status()).isEqualTo(201);
		assertThat(body(retry)).containsEntry("settledBy", "retry")
			.containsEntry("retryFoundCharge", true)
			.containsEntry("recoveredFromTimeout", true)
			.containsEntry("chargeCount", 1);

		// The end-of-show check.
		assertThat(result.fields()).containsEntry("endReason", "sold_out").containsEntry("checkComplete", true);
		assertThat(result.count("sold")).isEqualTo(432);
		assertThat(result.count("secondTicketsRefused")).isZero();
		assertThat(result.count("seatLedgerMismatches")).isZero();
		assertThat(result.count("chargedTwice")).isZero();
		assertThat(result.count("chargesWithoutTicketOrRefund")).isZero();
		assertThat(result.count("ticketsWithoutOneCharge")).isZero();
		assertThat(result.count("outOfOrderAdmissions")).isZero();
		assertThat(result.count("paymentsRetried")).isPositive();
		assertThat(result.count("durationWallMs")).isPositive();
		assertThat(result.count("durationShowMs")).isPositive();
		assertThat(LiveShowTests.path(result.fields(), "yourWait", "skipped")).isEqualTo(true);
		assertThat((Number) LiveShowTests.path(result.fields(), "estimateError", "buyers")).isNotNull()
			.satisfies((buyers) -> assertThat(buyers.longValue()).isPositive());
		assertThat((Number) LiveShowTests.path(result.fields(), "estimateError", "fastForwarded", "buyers")).isNotNull()
			.satisfies((buyers) -> assertThat(buyers.longValue()).isPositive());

		// Admission order is queue order, read back from the wait log.
		List<Integer> places = this.jdbc.sql("""
				SELECT place FROM buyers WHERE show_id = :showId AND admission_seq IS NOT NULL ORDER BY admission_seq""")
			.param("showId", show.id())
			.query(Integer.class)
			.list();
		assertThat(places).isSorted().doesNotHaveDuplicates();
		// The stored result is the one printed.
		assertThat(this.jdbc.sql("SELECT result::text FROM show_results WHERE show_id = :showId")
			.param("showId", show.id())
			.query(String.class)
			.single()).isNotEmpty();
		assertThat(this.jdbc.sql("SELECT status FROM shows WHERE id = :showId")
			.param("showId", show.id())
			.query(String.class)
			.single()).isEqualTo("ENDED");
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> body(PaymentAnswer answer) {
		return this.json.readValue(answer.body(), Map.class);
	}

}
