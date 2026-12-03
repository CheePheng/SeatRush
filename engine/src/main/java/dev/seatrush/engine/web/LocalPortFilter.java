package dev.seatrush.engine.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Keeps each port to its own routes (ARCHITECTURE.md D37, Section 9's table): on the API port only
 * {@code /api/v1/**}; on Pretend Bank's port ({@link PretendBankConnector}) only {@code /bank/**}
 * and the bank's callback route. Everything else, Spring's {@code /error} route included, answers
 * {@code 404} from here, before any controller runs. It decides by the port the request came in
 * on, never by the address it came from.
 *
 * <p>It checks the path Tomcat routes (decoded and normalized), and answers {@code 404} for any
 * request whose raw path differs from it (encoded characters, {@code ..}, {@code ;} parameters,
 * doubled slashes): no route of the engine needs them, and a raw path that differs from the routed
 * one could otherwise pass the check as one route and reach another.
 *
 * <p>The management port (8081) is a separate server, so this filter does not run there; it serves
 * only what the management settings expose. Error dispatches are not filtered: a {@code 404} or
 * {@code 500} of an allowed route still gets its error page.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LocalPortFilter extends OncePerRequestFilter {

	/** The API, on the API port. */
	public static final String API_PREFIX = "/api/v1/";

	/** Pretend Bank, on the bank's port. */
	public static final String BANK_PREFIX = "/bank/";

	/** The engine's route for the bank's callbacks, on the bank's port. */
	public static final String CALLBACK_PATH = "/callbacks/pretend-bank";

	static final String NOT_FOUND_BODY = "{\"type\":\"about:blank\",\"title\":\"Not Found\",\"status\":404}";

	private final PretendBankConnector bank;

	public LocalPortFilter(PretendBankConnector bank) {
		this.bank = bank;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (allowed(request.getLocalPort(), request.getRequestURI(), routedPath(request), this.bank.localPort())) {
			chain.doFilter(request, response);
			return;
		}
		response.setStatus(HttpServletResponse.SC_NOT_FOUND);
		response.setContentType("application/problem+json");
		byte[] body = NOT_FOUND_BODY.getBytes(StandardCharsets.UTF_8);
		response.setContentLength(body.length);
		response.getOutputStream().write(body);
	}

	/**
	 * Whether a request may pass.
	 * @param localPort the port it came in on
	 * @param rawPath its path as sent
	 * @param routedPath its path as Tomcat routes it
	 * @param bankPort the bank connector's port, -1 if it does not listen
	 */
	static boolean allowed(int localPort, String rawPath, String routedPath, int bankPort) {
		if (!rawPath.equals(routedPath)) {
			return false;
		}
		if (bankPort > 0 && localPort == bankPort) {
			return routedPath.startsWith(BANK_PREFIX) || routedPath.equals(CALLBACK_PATH);
		}
		return routedPath.startsWith(API_PREFIX);
	}

	private static String routedPath(HttpServletRequest request) {
		String pathInfo = request.getPathInfo();
		return request.getContextPath() + request.getServletPath() + ((pathInfo != null) ? pathInfo : "");
	}

}
