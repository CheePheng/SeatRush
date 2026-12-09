package dev.seatrush.engine.report;

import java.net.InetAddress;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

import org.springframework.stereotype.Component;

/**
 * The remote address of the first API request since the engine started (Section 9: M9 records which address the
 * Durable Object's traffic comes from), for the engine report, which {@code /api/v1/engine/stats} publishes. Only an
 * address that cannot be a visitor's is kept as it is: loopback, private, link-local, shared ({@code 100.64.0.0/10})
 * or unique local ({@code fc00::/7}). Any other is reported as {@value #PUBLIC}, so the report would never publish a
 * visitor's address if the platform ever passed one on.
 */
@Component
public class FirstApiRequest {

	static final String PUBLIC = "a public address (not shown)";

	private final AtomicReference<@Nullable String> from = new AtomicReference<>();

	/** Records the address of the first request; true for the first call only. */
	public boolean record(String remoteAddress) {
		return this.from.compareAndSet(null, describe(remoteAddress));
	}

	/** The first request's address as {@link #describe} gives it, or null before the first request. */
	public @Nullable String from() {
		return this.from.get();
	}

	static String describe(String address) {
		InetAddress parsed;
		try {
			parsed = InetAddress.ofLiteral(address);
		}
		catch (IllegalArgumentException ex) {
			return PUBLIC;
		}
		byte[] bytes = parsed.getAddress();
		boolean shared = bytes.length == 4 && (bytes[0] & 0xff) == 100 && (bytes[1] & 0xc0) == 64;
		boolean uniqueLocal = bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
		boolean local = parsed.isLoopbackAddress() || parsed.isSiteLocalAddress() || parsed.isLinkLocalAddress();
		return (local || shared || uniqueLocal) ? parsed.getHostAddress() : PUBLIC;
	}

}
