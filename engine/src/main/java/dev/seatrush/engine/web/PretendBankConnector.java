package dev.seatrush.engine.web;

import java.net.InetAddress;

import org.apache.catalina.connector.Connector;
import org.apache.coyote.AbstractProtocol;
import org.apache.coyote.http11.Http11NioProtocol;
import org.jspecify.annotations.Nullable;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * The second HTTP connector, for Pretend Bank and its callback route (ARCHITECTURE.md D13, D37). It
 * is bound to {@value #ADDRESS}, so the operating system, not a check of the caller's address,
 * keeps it out of reach from outside the container. The address is fixed here, not a setting. The
 * port is {@code seatrush.pretend-bank.port}: 8090 as shipped, 0 (any free port) in the tests that
 * start the web server.
 *
 * <p>It serves the same application as the API port; {@link LocalPortFilter} keeps each port to its
 * own routes. The management server (8081) is a separate server with its own connector, so this
 * customizer, which only the engine's own web server factory meets, adds nothing there.
 */
@Component
public class PretendBankConnector implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

	/** The only address the bank's connector listens on. */
	public static final String ADDRESS = "127.0.0.1";

	private final int port;

	private volatile @Nullable Connector connector;

	public PretendBankConnector(@Value("${seatrush.pretend-bank.port}") int port) {
		if (port < 0 || port > 65_535) {
			throw new IllegalArgumentException("seatrush.pretend-bank.port must be 0 to 65535, not " + port);
		}
		this.port = port;
	}

	@Override
	public void customize(TomcatServletWebServerFactory factory) {
		Connector bank = new Connector(Http11NioProtocol.class.getName());
		bank.setPort(this.port);
		// Tomcat's endpoint takes the address from the protocol handler, set here directly: Connector.setProperty
		// reaches it by reflection, which the native image refused at start-up (Step 2's first image, 2026-12-09).
		protocol(bank).setAddress(InetAddress.ofLiteral(ADDRESS));
		factory.addAdditionalConnectors(bank);
		this.connector = bank;
	}

	/** The port as configured: 8090 as shipped, 0 for any free port. */
	public int configuredPort() {
		return this.port;
	}

	/** The port the connector listens on, or -1 if it does not listen (no web server, or not started). */
	public int localPort() {
		Connector bank = this.connector;
		return (bank != null) ? bank.getLocalPort() : -1;
	}

	/** The address the connector's endpoint binds, such as {@code 127.0.0.1}; null before the web server was made. */
	public @Nullable String boundAddress() {
		Connector bank = this.connector;
		InetAddress address = (bank != null) ? protocol(bank).getAddress() : null;
		return (address != null) ? address.getHostAddress() : null;
	}

	private static AbstractProtocol<?> protocol(Connector connector) {
		return (AbstractProtocol<?>) connector.getProtocolHandler();
	}

}
