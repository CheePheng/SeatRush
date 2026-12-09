package dev.seatrush.engine.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import dev.seatrush.engine.report.FirstApiRequest;
import dev.seatrush.engine.web.LocalPortFilter;

/**
 * What every API request passes first, after the port filter (Section 5, Versioning; Section 9):
 * the Durable Object sends {@code X-Engine-Api: 1}, and an engine that speaks another version (or a
 * request that names none) answers {@code 503 engine_restarting}, so the Durable Object drains and
 * restarts the container on the current image. And, once per start, the remote address of the first
 * API request is logged (Section 9: M9 records which address Durable Object traffic comes from; on
 * Cloudflare it is the platform's, never a visitor's, whose address the Worker does not forward), and since
 * Step 2 also kept for the engine report ({@link FirstApiRequest}), as nothing the container logs can be read there.
 * Nothing else about any request is logged (Section 11).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
class ApiGuardFilter extends OncePerRequestFilter {

	/** The API version this engine speaks: the path's {@code v1}, and {@code X-Engine-Api}. */
	static final String API_VERSION = "1";

	static final String VERSION_HEADER = "X-Engine-Api";

	/** How long a client waits before trying again while the engine restarts. */
	static final int RESTARTING_RETRY_SECONDS = 10;

	private static final Logger logger = LoggerFactory.getLogger(ApiGuardFilter.class);

	private final ActionKeys keys;

	private final FirstApiRequest firstRequest;

	ApiGuardFilter(ActionKeys keys, FirstApiRequest firstRequest) {
		this.keys = keys;
		this.firstRequest = firstRequest;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !request.getRequestURI().startsWith(LocalPortFilter.API_PREFIX);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (this.firstRequest.record(request.getRemoteAddr())) {
			logger.info("The first API request since the engine started came from {}", request.getRemoteAddr());
		}
		if (!API_VERSION.equals(request.getHeader(VERSION_HEADER))) {
			ApiAnswer answer = this.keys.answer(ApiProblem.engineRestarting(RESTARTING_RETRY_SECONDS));
			response.setStatus(answer.status());
			response.setContentType(ApiAnswer.PROBLEM_JSON.toString());
			response.setHeader("Retry-After", String.valueOf(RESTARTING_RETRY_SECONDS));
			byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
			response.setContentLength(body.length);
			response.getOutputStream().write(body);
			return;
		}
		chain.doFilter(request, response);
	}

}
