package dev.seatrush.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import dev.seatrush.engine.testdb.TestDatabase;
import dev.seatrush.engine.testdb.ZonkyDatabase;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringApplicationShutdownHandlers;

/**
 * The engine for local development. {@code .\mvnw.cmd spring-boot:test-run} starts this class: an
 * embedded PostgreSQL 18 (zonky, no Docker), then the engine on its usual ports, the API on 8080
 * and the management server on 8081. Other ports: add
 * {@code "-Dspring-boot.run.arguments=--server.port=18080"}, for example.
 *
 * <p>On Ctrl+C, or any other normal JVM shutdown, Spring Boot's shutdown hook closes the engine,
 * then runs Boot's shutdown handlers, and one of them stops PostgreSQL: the database is thrown
 * away, as it is when the real container sleeps. zonky's own shutdown hook is off, so nothing else
 * stops it. {@code DevEngineApplicationTests} checks that handler against the way Boot runs them;
 * Ctrl+C itself is tried by hand (TASKS.md).
 *
 * <p>A forced stop, or closing the console window on Windows, ends the JVM before any hook runs and
 * leaves PostgreSQL running; the next test run or dev start stops it (see {@link ZonkyDatabase}).
 * Boot adds its hook to the JVM only once the engine has begun to start, so Ctrl+C while
 * PostgreSQL itself is still starting does not stop it either (read in Boot's code, not tried).
 */
public final class DevEngineApplication {

	private DevEngineApplication() {
	}

	public static void main(String[] args) {
		start(args, ZonkyDatabase.start(false),
				(engineArgs) -> SpringApplication.from(EngineApplication::main).run(engineArgs),
				SpringApplication.getShutdownHandlers());
	}

	/**
	 * Starts the engine on a running database, and has Boot's shutdown handlers stop the database.
	 * Every step after the database started is inside the {@code try}: a failed start, whether an
	 * exception or an Error (such as a missing class), stops the database at once.
	 * @param shutdownHandlers Boot's shutdown handlers. Boot runs them once it has closed the
	 * engine's context, so the engine's connection pool closes while PostgreSQL still runs; it runs
	 * them newest first; and it tells them apart by identity.
	 */
	static void start(String[] args, TestDatabase database, Consumer<String[]> engine,
			SpringApplicationShutdownHandlers shutdownHandlers) {
		try {
			// Before the start, so that a Ctrl+C while the engine starts also stops PostgreSQL.
			Runnable stopDuringTheStart = database::close;
			shutdownHandlers.add(stopDuringTheStart);
			engine.accept(withDatabase(args, database));
			// Again now, after the handler that Boot's logging added during the start, so that this
			// one runs first and PostgreSQL's last lines still reach the log. The new one is added
			// before the old one is removed, so that one is always in place.
			Runnable stopBeforeLogging = database::close;
			shutdownHandlers.add(stopBeforeLogging);
			shutdownHandlers.remove(stopDuringTheStart);
		}
		catch (Throwable ex) {
			// If a handler has already stopped the database, closing it again does nothing.
			try {
				database.close();
			}
			catch (RuntimeException closeFailure) {
				ex.addSuppressed(closeFailure);
			}
			throw ex;
		}
	}

	private static String[] withDatabase(String[] args, TestDatabase database) {
		List<String> all = new ArrayList<>(List.of(args));
		all.add("--spring.datasource.url=" + database.jdbcUrl());
		all.add("--spring.datasource.username=" + database.username());
		all.add("--spring.datasource.password=" + database.password());
		return all.toArray(String[]::new);
	}

}
