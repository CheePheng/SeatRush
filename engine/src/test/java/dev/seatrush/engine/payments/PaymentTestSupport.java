package dev.seatrush.engine.payments;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;

import dev.seatrush.engine.bank.PretendBankOutbox;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.HoldOutcome;
import dev.seatrush.engine.seats.SeatCheck;
import dev.seatrush.engine.seats.SeatService;
import dev.seatrush.engine.seats.SeatSettings;
import dev.seatrush.engine.seats.ShowSeats;
import dev.seatrush.engine.seats.TestShows;
import dev.seatrush.engine.seats.TestShows.TestShow;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import dev.seatrush.engine.web.PretendBankConnector;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the payment tests share: the one payment test context ({@link PaymentTest}), shows of their
 * own with show clocks moved by hand, and ways to watch the payments, the bank's ledger and its
 * callbacks.
 */
@PaymentTest
abstract class PaymentTestSupport {

	static final int PRICE = 48;

	/** When a late charge's first callback is due: the late answer at 6 s, then 10 s. */
	static final Duration LATE_CHARGE_CALLBACK = Duration.ofSeconds(16);

	/** A bank row, as stored. */
	record BankRow(UUID key, String status, @Nullable Integer amountCoins, @Nullable String payerRef) {
	}

	/** A show of its own, with its own show clock, moved by hand. */
	record Scene(TestShow show, ManualWallClock wall) {

		ShowSeats seats() {
			return this.show.seats();
		}

		UUID id() {
			return this.show.id();
		}

		UUID buyer(int index) {
			return this.show.buyer(index);
		}

	}

	@Autowired
	protected ShowStore shows;

	@Autowired
	protected SeatService seats;

	@Autowired
	protected PaymentService payments;

	@Autowired
	protected PaymentReconciler reconciler;

	@Autowired
	protected PretendBankOutbox outbox;

	@Autowired
	protected PretendBankConnector bankConnector;

	@Autowired
	protected MutableClock clock;

	@Autowired
	protected FaultyBank bank;

	@Autowired
	protected JdbcClient jdbc;

	@Autowired
	protected JsonMapper json;

	@Autowired
	protected MoneyCheck moneyCheck;

	@Autowired
	protected SeatCheck seatCheck;

	@Autowired
	protected TransactionTemplate transactions;

	@Value("${local.server.port}")
	protected int apiPort;

	/**
	 * Switches the faults off, and settles whatever a test left open, so the next test's reconciler
	 * and callbacks start from a clean slate. Best effort: it never hides a test's own failure.
	 */
	@AfterEach
	void switchFaultsOffAndSettleWhatIsLeft() {
		this.bank.reset();
		try {
			for (int round = 0; round < 10; round++) {
				this.clock.advance(Duration.ofSeconds(31));
				boolean sent = !this.outbox.deliverDue().isEmpty();
				boolean reconciled = !this.reconciler.reconcileOnce().isEmpty();
				if (!sent && !reconciled) {
					return;
				}
			}
		}
		catch (RuntimeException ex) {
			System.out.println("payments: settling what a test left open failed: " + ex);
		}
	}

	Scene scene(Hall hall, int buyers) {
		ManualWallClock wall = new ManualWallClock();
		TestShow show = TestShows.create(this.shows, this.seats, hall, new ShowClock(wall), SeatSettings.STANDARD, buyers);
		return new Scene(show, wall);
	}

	HoldOutcome.Held hold(Scene scene, int buyer, int seatId) {
		HoldOutcome outcome = this.seats.hold(scene.seats(), scene.buyer(buyer), seatId, false);
		assertThat(outcome).isInstanceOf(HoldOutcome.Held.class);
		return (HoldOutcome.Held) outcome;
	}

	PaymentAnswer pay(Scene scene, int buyer, String key, HoldOutcome.Held held, boolean staged) {
		return this.payments.pay(scene.seats(), scene.buyer(buyer), key, new PaymentRequest(held.holdId(), PRICE),
				staged);
	}

	@SuppressWarnings("unchecked")
	Map<String, Object> body(PaymentAnswer answer) {
		return this.json.readValue(answer.body(), Map.class);
	}

	@SuppressWarnings("unchecked")
	Map<String, Object> body(String answer) {
		return this.json.readValue(answer, Map.class);
	}

	@SuppressWarnings("unchecked")
	static String ticketId(Map<String, Object> captured) {
		return (String) ((Map<String, Object>) Objects.requireNonNull(captured.get("ticket"))).get("ticketId");
	}

	@SuppressWarnings("unchecked")
	static String refundStatus(Map<String, Object> problem) {
		return (String) ((Map<String, Object>) Objects.requireNonNull(problem.get("refund"))).get("status");
	}

	Payment payment(UUID paymentId) {
		return this.payments.find(paymentId).orElseThrow();
	}

	/** The hold's payments, oldest first. */
	List<Payment> paymentsOf(UUID holdId) {
		return this.jdbc.sql("SELECT " + PaymentService.COLUMNS + " FROM payments WHERE hold_id = :holdId ORDER BY created_at_wall_ms, id")
			.param("holdId", holdId)
			.query(PaymentService::payment)
			.list();
	}

	/** Waits until the hold has a payment, and returns its id. */
	UUID awaitPaymentFor(UUID holdId) {
		return within(Duration.ofSeconds(10), () -> paymentsOf(holdId).stream().findFirst().map(Payment::id).orElse(null));
	}

	/** Waits until the bank has a row for the key. */
	BankRow awaitBankRow(UUID key) {
		return within(Duration.ofSeconds(10), () -> bankRow(key).orElse(null));
	}

	Optional<BankRow> bankRow(UUID key) {
		return this.jdbc.sql("SELECT key, status, amount_coins, payer_ref FROM bank.charges WHERE key = :key")
			.param("key", key)
			.query((rs, row) -> new BankRow(Objects.requireNonNull(rs.getObject("key", UUID.class)), rs.getString("status"),
					rs.getObject("amount_coins", Integer.class), rs.getString("payer_ref")))
			.optional();
	}

	/** The bank's rows for a show's charges (voids have no show). */
	List<BankRow> bankRowsOfShow(UUID showId) {
		return this.jdbc.sql("SELECT key, status, amount_coins, payer_ref FROM bank.charges WHERE show_id = :showId")
			.param("showId", showId)
			.query((rs, row) -> new BankRow(Objects.requireNonNull(rs.getObject("key", UUID.class)), rs.getString("status"),
					rs.getObject("amount_coins", Integer.class), rs.getString("payer_ref")))
			.list();
	}

	long count(String sql, Map<String, ?> params) {
		JdbcClient.StatementSpec spec = this.jdbc.sql(sql);
		for (Map.Entry<String, ?> param : params.entrySet()) {
			spec = spec.param(param.getKey(), param.getValue());
		}
		return Objects.requireNonNull(spec.query(Long.class).single());
	}

	/** The copies sent now that belong to the key's charge. */
	List<PretendBankOutbox.Delivery> deliverDueFor(UUID key) {
		return this.outbox.deliverDue().stream().filter((delivery) -> delivery.event().chargeKey().equals(key)).toList();
	}

	/** Polls until {@code check} gives a value, at most {@code limit}. */
	static <T> T within(Duration limit, Callable<@Nullable T> check) {
		long deadline = System.nanoTime() + limit.toNanos();
		while (true) {
			try {
				T value = check.call();
				if (value != null) {
					return value;
				}
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Not reached within " + limit);
			}
			try {
				Thread.sleep(10);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(ex);
			}
		}
	}

	/** Polls until {@code condition} holds, at most {@code limit}. */
	static void until(Duration limit, BooleanSupplier condition) {
		within(limit, () -> condition.getAsBoolean() ? Boolean.TRUE : null);
	}

	static String key() {
		return UUID.randomUUID().toString();
	}

}
