package dev.seatrush.engine.bank;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import dev.seatrush.engine.jobs.BackgroundLoop;
import dev.seatrush.engine.web.LocalPortFilter;
import dev.seatrush.engine.web.PretendBankConnector;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Pretend Bank's callbacks (ARCHITECTURE.md 6.4): every charge and refund puts an event into
 * {@code bank.outbox} in the transaction that made it, and this sender posts each event twice to
 * the engine's callback route on the loopback port, the second copy 1 to 3 s after the first. Both
 * copies carry the same event id, so the engine keeps one. Duplicate delivery therefore happens for
 * every event, and reordered delivery whenever a refund's event is due before its charge's.
 *
 * <p>It leases the events that are due in one short transaction, with {@code FOR UPDATE SKIP
 * LOCKED}, and sends them outside it, in the order they fell due. A copy the engine answered with
 * a 2xx or a 4xx counts as sent (a 4xx means the engine does not want it); after a 5xx, or no
 * answer, it is sent again a second later. Its times are wall-clock milliseconds from the engine's
 * injected clock.
 *
 * <p>It runs on its own every 250 ms once started ({@code seatrush.jobs.auto-startup}); tests call
 * {@link #deliverDue()} themselves.
 *
 * <p>The event it posts is registered for JSON binding in the native image, which Spring's AOT step
 * does not do for {@code RestClient} calls (ARCHITECTURE.md Section 14).
 */
@Component
@RegisterReflectionForBinding(PretendBankOutbox.Event.class)
public class PretendBankOutbox implements SmartLifecycle {

	/** An event as posted to the engine. */
	public record Event(UUID eventId, String kind, UUID chargeId, UUID chargeKey, @Nullable UUID showId,
			@Nullable String payerRef, @Nullable Integer amountCoins, @Nullable UUID refundId) {
	}

	/**
	 * One copy sent.
	 * @param copy 1 or 2
	 * @param status the engine's HTTP status, or -1 if it did not answer
	 * @param answer the engine's answer, or the error
	 */
	public record Delivery(Event event, int copy, int status, String answer) {

		/** Whether the copy counts as sent. */
		public boolean taken() {
			return this.status >= 200 && this.status < 500;
		}

	}

	/** The route on the engine that takes the bank's callbacks (on the bank's port, D37). */
	public static final String CALLBACK_PATH = LocalPortFilter.CALLBACK_PATH;

	/** How long a leased event stays out of other senders' reach while it is sent. */
	static final Duration LEASE = Duration.ofSeconds(30);

	static final int BATCH = 50;

	static final String LEASE_DUE = """
			WITH due AS (SELECT event_id, due_at FROM bank.outbox
			              WHERE copies_sent < 2 AND due_at <= :nowWallMs
			              ORDER BY due_at, event_id LIMIT :batch
			              FOR UPDATE SKIP LOCKED)
			UPDATE bank.outbox o
			   SET due_at = :leasedUntil
			  FROM due, bank.charges c
			 WHERE o.event_id = due.event_id AND c.id = o.charge_id
			RETURNING o.event_id, o.kind, o.charge_id, c.key, c.show_id, c.payer_ref, c.amount_coins, o.refund_id,
			          o.copies_sent, due.due_at AS was_due""";

	/** A copy was taken: count it, and set when the next copy is due. */
	static final String SENT = """
			UPDATE bank.outbox SET copies_sent = copies_sent + 1, due_at = :nextDue
			 WHERE event_id = :eventId AND copies_sent = :copiesSent""";

	/** A copy was not taken: send it again later. */
	static final String NOT_SENT = """
			UPDATE bank.outbox SET due_at = :retryAt WHERE event_id = :eventId AND copies_sent = :copiesSent""";

	private final PretendBankDatabase database;

	private final PretendBankSettings settings;

	private final PretendBankConnector connector;

	private final Clock clock;

	private final RestClient http;

	private final boolean autoStartup;

	private final BackgroundLoop loop = new BackgroundLoop("Pretend Bank's callback sender");

	private final AtomicLong copiesSent = new AtomicLong();

	public PretendBankOutbox(PretendBankDatabase database, PretendBankSettings settings, PretendBankConnector connector,
			Clock clock, JsonMapper jsonMapper, @Value("${seatrush.jobs.auto-startup:true}") boolean autoStartup) {
		this.database = database;
		this.settings = settings;
		this.connector = connector;
		this.clock = clock;
		this.autoStartup = autoStartup;
		HttpClient client = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(1))
			.version(HttpClient.Version.HTTP_1_1)
			.build();
		JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(client);
		// The engine's callback may refund at the bank before it answers: up to one connect and one
		// read of its own.
		requests.setReadTimeout(Duration.ofSeconds(10));
		this.http = RestClient.builder()
			.requestFactory(requests)
			.configureMessageConverters(
					(converters) -> converters.withJsonConverter(new JacksonJsonHttpMessageConverter(jsonMapper)))
			.build();
	}

	/**
	 * Sends every copy that is due now, oldest first, and returns what each got.
	 */
	public List<Delivery> deliverDue() {
		long now = this.clock.millis();
		List<Leased> leased = this.database.inTransaction(() -> this.database.jdbc()
			.sql(LEASE_DUE)
			.param("nowWallMs", now)
			.param("batch", BATCH)
			.param("leasedUntil", now + LEASE.toMillis())
			.query(PretendBankOutbox::leased)
			.list());
		List<Leased> inOrder = new ArrayList<>(leased);
		inOrder.sort(Comparator.comparingLong(Leased::wasDue).thenComparing((event) -> event.event().eventId()));
		List<Delivery> deliveries = new ArrayList<>(inOrder.size());
		for (Leased event : inOrder) {
			Delivery delivery = send(event);
			deliveries.add(delivery);
			if (delivery.taken()) {
				long nextDue = event.wasDue() + secondCopyGap(event.event().eventId());
				this.database.jdbc()
					.sql(SENT)
					.param("nextDue", nextDue)
					.param("eventId", event.event().eventId())
					.param("copiesSent", event.copiesSent())
					.update();
				this.copiesSent.incrementAndGet();
			}
			else {
				this.database.jdbc()
					.sql(NOT_SENT)
					.param("retryAt", this.clock.millis() + this.settings.redeliverAfter().toMillis())
					.param("eventId", event.event().eventId())
					.param("copiesSent", event.copiesSent())
					.update();
			}
		}
		return deliveries;
	}

	/** Copies the engine has taken since the engine started. */
	public long copiesSent() {
		return this.copiesSent.get();
	}

	/** The gap between an event's two copies: 1 to 3 s, fixed by the event's id. */
	long secondCopyGap(UUID eventId) {
		long min = this.settings.secondCallbackMin().toMillis();
		long max = this.settings.secondCallbackMax().toMillis();
		return min + new SplittableRandom(eventId.getMostSignificantBits() ^ eventId.getLeastSignificantBits())
			.nextLong(max - min + 1);
	}

	private Delivery send(Leased leased) {
		int copy = leased.copiesSent() + 1;
		int port = this.connector.localPort();
		if (port < 0) {
			return new Delivery(leased.event(), copy, -1, "the bank's port is not listening");
		}
		try {
			return this.http.post()
				.uri("http://" + PretendBankConnector.ADDRESS + ":" + port + CALLBACK_PATH)
				.contentType(MediaType.APPLICATION_JSON)
				.body(leased.event())
				.exchange((request, response) -> new Delivery(leased.event(), copy, response.getStatusCode().value(),
						new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)));
		}
		catch (RestClientException ex) {
			return new Delivery(leased.event(), copy, -1, ex.toString());
		}
	}

	private static Leased leased(ResultSet rs, int row) throws SQLException {
		Event event = new Event(Objects.requireNonNull(rs.getObject("event_id", UUID.class)), rs.getString("kind"),
				Objects.requireNonNull(rs.getObject("charge_id", UUID.class)),
				Objects.requireNonNull(rs.getObject("key", UUID.class)), rs.getObject("show_id", UUID.class),
				rs.getString("payer_ref"), rs.getObject("amount_coins", Integer.class),
				rs.getObject("refund_id", UUID.class));
		return new Leased(event, rs.getInt("copies_sent"), rs.getLong("was_due"));
	}

	private record Leased(Event event, int copiesSent, long wasDue) {
	}

	@Override
	public boolean isAutoStartup() {
		return this.autoStartup;
	}

	@Override
	public void start() {
		this.loop.start("pretend-bank-outbox", this.settings.deliverEvery(), this::deliverDue);
	}

	@Override
	public void stop() {
		this.loop.stop();
	}

	@Override
	public boolean isRunning() {
		return this.loop.isRunning();
	}

}
