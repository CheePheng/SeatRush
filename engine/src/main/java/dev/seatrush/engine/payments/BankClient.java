package dev.seatrush.engine.payments;

import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import dev.seatrush.engine.web.PretendBankConnector;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/**
 * The engine's HTTP client for Pretend Bank (ARCHITECTURE.md D13, 6.4): {@code RestClient} on the
 * JDK's HTTP client, connect timeout 1 s and read timeout 4 s, to the bank's loopback port. The
 * staged timeout is therefore a real timeout on a real socket.
 *
 * <p>No bank call runs inside a database transaction: every call first checks
 * {@link TransactionSynchronizationManager#isActualTransactionActive()} and refuses to run if a
 * transaction is active, so a {@code @Transactional} pay method, or a reconciler that keeps row
 * locks across bank calls, fails at once instead of holding locks and connections for seconds.
 *
 * <p>It does not retry: on the visitor's request a timeout must reach the visitor as {@code 202}.
 * The reconciler retries through {@link ReconcilerBank}.
 *
 * <p>The bodies it sends and reads are registered for JSON binding in the native image, which
 * Spring's AOT step does not do for {@code RestClient} calls (ARCHITECTURE.md Section 14).
 */
@Component
@RegisterReflectionForBinding({ BankClient.ChargeBody.class, BankCharge.class, BankRefund.class,
		BankClient.PayerCharges.class })
public class BankClient {

	/** The staging header (6.4, said on the page). */
	public static final String SCENARIO_HEADER = "X-Pretend-Bank-Scenario";

	/** The staged scenario: the bank commits the charge, then answers after its read timeout. */
	public static final String ANSWER_LATE = "answer-late";

	record ChargeBody(UUID key, UUID showId, String payerRef, int amountCoins) {
	}

	record PayerCharges(String payerRef, UUID showId, List<BankCharge> charges) {
	}

	private final PretendBankConnector connector;

	private final RestClient rest;

	public BankClient(PretendBankConnector connector, PaymentSettings settings, JsonMapper jsonMapper) {
		this.connector = connector;
		HttpClient client = HttpClient.newBuilder()
			.connectTimeout(settings.connectTimeout())
			// HTTP/1.1 only: no upgrade attempt to HTTP/2 on a plain connection.
			.version(HttpClient.Version.HTTP_1_1)
			.build();
		JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(client);
		requests.setReadTimeout(settings.readTimeout());
		this.rest = RestClient.builder()
			.requestFactory(requests)
			.configureMessageConverters(
					(converters) -> converters.withJsonConverter(new JacksonJsonHttpMessageConverter(jsonMapper)))
			.build();
	}

	/**
	 * Charges the key once; the bank's {@code POST} is idempotent per key.
	 * @param staged whether to send the staging header, so the bank answers late
	 * @return the charge, a replay of it, or the void that refuses it
	 * @throws BankUnavailableException if the bank gave no usable answer
	 */
	public BankCharge charge(UUID key, UUID showId, UUID payer, int amountCoins, boolean staged) {
		requireNoTransaction();
		return call(() -> {
			RestClient.RequestBodySpec request = this.rest.post()
				.uri(url("/bank/charges"))
				.contentType(MediaType.APPLICATION_JSON);
			if (staged) {
				request = request.header(SCENARIO_HEADER, ANSWER_LATE);
			}
			return required(request.body(new ChargeBody(key, showId, payer.toString(), amountCoins))
				.retrieve()
				.body(BankCharge.class));
		});
	}

	/** The key's charge or void, or empty if the bank never saw the key. */
	public Optional<BankCharge> findCharge(UUID key) {
		requireNoTransaction();
		return call(() -> this.rest.get().uri(url("/bank/charges/" + key)).exchange((request, response) -> {
			HttpStatusCode status = response.getStatusCode();
			if (status.value() == 404) {
				return Optional.empty();
			}
			if (status.is5xxServerError()) {
				throw new BankUnavailableException("Pretend Bank answered " + status.value());
			}
			if (!status.is2xxSuccessful()) {
				throw new IllegalStateException("Pretend Bank answered " + status.value() + " for key " + key);
			}
			return Optional.of(required(response.bodyTo(BankCharge.class)));
		}));
	}

	/** Voids the key; the answer is the void, or the charge that got there first. */
	public BankCharge voidCharge(UUID key) {
		requireNoTransaction();
		return call(() -> required(this.rest.post().uri(url("/bank/charges/" + key + "/void")).retrieve().body(BankCharge.class)));
	}

	/** Refunds the key's charge; a repeat returns the first refund. */
	public BankRefund refund(UUID key) {
		requireNoTransaction();
		return call(() -> required(this.rest.post().uri(url("/bank/charges/" + key + "/refund")).retrieve().body(BankRefund.class)));
	}

	/** The payer's charges in the show, refunded ones included: what {@code chargeCount} counts. */
	public List<BankCharge> payerCharges(UUID payer, UUID showId) {
		requireNoTransaction();
		return call(() -> required(this.rest.get()
			.uri(url("/bank/payers/" + payer + "/charges?show=" + showId))
			.retrieve()
			.body(PayerCharges.class)).charges());
	}

	/**
	 * Refuses to call the bank inside a database transaction (6.4).
	 * @throws IllegalStateException if a transaction is active on this thread
	 */
	static void requireNoTransaction() {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException(
					"A call to Pretend Bank inside a database transaction: bank calls run outside transactions (ARCHITECTURE.md 6.4)");
		}
	}

	private String url(String path) {
		int port = this.connector.localPort();
		if (port < 0) {
			throw new IllegalStateException("Pretend Bank does not listen: this engine has no web server");
		}
		return "http://" + PretendBankConnector.ADDRESS + ":" + port + path;
	}

	private static <T> T call(Supplier<T> call) {
		try {
			return call.get();
		}
		catch (ResourceAccessException ex) {
			boolean timedOut = timedOut(ex);
			throw new BankUnavailableException(
					(timedOut ? "Pretend Bank did not answer in time: " : "Pretend Bank could not be reached: ") + ex.getMessage(),
					timedOut, ex);
		}
		catch (HttpServerErrorException ex) {
			throw new BankUnavailableException("Pretend Bank answered " + ex.getStatusCode().value(), false, ex);
		}
	}

	/** A read that timed out; a connect that timed out is a failure to reach the bank. */
	private static boolean timedOut(Throwable ex) {
		for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
			if (cause instanceof HttpConnectTimeoutException) {
				return false;
			}
			if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
				return true;
			}
		}
		return false;
	}

	private static <T> T required(T body) {
		if (body == null) {
			throw new IllegalStateException("Pretend Bank answered without a body");
		}
		return body;
	}

}
