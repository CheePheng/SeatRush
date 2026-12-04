package dev.seatrush.management;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.boot.actuate.autoconfigure.web.ManagementContextConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.ManagementContextType;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Keeps the management port (8081) to its two routes (ARCHITECTURE.md D37, Section 9): health
 * ({@code /actuator/health} and its probe groups) and the engine report ({@code /actuator/engine}).
 * The exposure settings already hide every other endpoint; this also answers {@code 404} for the rest,
 * Spring's {@code /error} route included, which answered {@code 200} with status 999 there (found in
 * M1's review, left to M5's port tests). A filter of the management server's own context (listed in
 * {@code META-INF/spring/...ManagementContextConfiguration.imports}), so the API's server never meets it,
 * as the API's port filter never meets this server. Like that filter, it refuses a request whose raw
 * path differs from the routed one.
 *
 * <p>It lives outside {@code dev.seatrush.engine} on purpose: {@code @ManagementContextConfiguration}
 * is a {@code @Configuration}, and inside the engine's package the engine's own component scan would
 * add this filter to the API's server as well.
 */
@ManagementContextConfiguration(value = ManagementContextType.CHILD, proxyBeanMethods = false)
public class ManagementPortRoutes {

	static final String NOT_FOUND_BODY = "{\"type\":\"about:blank\",\"title\":\"Not Found\",\"status\":404}";

	@Bean
	OncePerRequestFilter managementPortRoutes() {
		return new RoutesFilter();
	}

	/** Whether a path is one of the management port's routes. */
	static boolean allowed(String rawPath, String routedPath) {
		if (!rawPath.equals(routedPath)) {
			return false;
		}
		return routedPath.equals("/actuator/health") || routedPath.startsWith("/actuator/health/")
				|| routedPath.equals("/actuator/engine");
	}

	static final class RoutesFilter extends OncePerRequestFilter implements Ordered {

		@Override
		public int getOrder() {
			return Ordered.HIGHEST_PRECEDENCE;
		}

		@Override
		protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
				throws ServletException, IOException {
			String pathInfo = request.getPathInfo();
			String routed = request.getContextPath() + request.getServletPath() + ((pathInfo != null) ? pathInfo : "");
			if (allowed(request.getRequestURI(), routed)) {
				chain.doFilter(request, response);
				return;
			}
			response.setStatus(HttpServletResponse.SC_NOT_FOUND);
			response.setContentType("application/problem+json");
			byte[] body = NOT_FOUND_BODY.getBytes(StandardCharsets.UTF_8);
			response.setContentLength(body.length);
			response.getOutputStream().write(body);
		}

	}

}
