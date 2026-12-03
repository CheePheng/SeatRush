package dev.seatrush.engine.payments;

import java.time.Duration;

import dev.seatrush.engine.show.ShowSettings;

/**
 * The engine's payment settings (ARCHITECTURE.md 6.4, D13), from {@code shared/show-settings.json}
 * since M4 (the price, and the {@code payments} group).
 * @param priceCoins the one price of a seat
 * @param connectTimeout how long the engine waits to connect to Pretend Bank
 * @param readTimeout how long it waits for the bank's answer: the timeout the staged late answer
 * runs into
 * @param recheckAfter when the reconciler first looks at a payment that is still open, after it was
 * recorded or its bank call failed
 * @param leaseFor how long the reconciler keeps a payment to itself once it has leased it; longer
 * than its retried bank calls take
 * @param voidAfter how old a payment the bank has no charge for must be before the reconciler voids
 * its key
 * @param reconcileEvery how often the reconciler runs (wall time)
 * @param leaseBatch how many payments the reconciler leases at once
 * @param claimFor how long a request's claim on its idempotency key lasts
 */
public record PaymentSettings(int priceCoins, Duration connectTimeout, Duration readTimeout, Duration recheckAfter,
		Duration leaseFor, Duration voidAfter, Duration reconcileEvery, int leaseBatch, Duration claimFor) {

	/**
	 * As shipped: 48 coins; connect 1 s, read 4 s; recheck after 20 s; lease 30 s; void after 30 s;
	 * every 2 s, 20 at a time; claims 15 s.
	 */
	public static final PaymentSettings STANDARD = from(ShowSettings.standard());

	/** The price and the payment timings of these show settings. */
	public static PaymentSettings from(ShowSettings settings) {
		ShowSettings.Payments payments = settings.payments();
		return new PaymentSettings(settings.priceCoins(), Duration.ofMillis(payments.connectTimeoutMs()),
				Duration.ofMillis(payments.readTimeoutMs()), Duration.ofMillis(payments.recheckAfterMs()),
				Duration.ofMillis(payments.leaseForMs()), Duration.ofMillis(payments.voidAfterMs()),
				Duration.ofMillis(payments.reconcileEveryMs()), payments.leaseBatch(),
				Duration.ofMillis(payments.claimForMs()));
	}

}
