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
 * then stops PostgreSQL, and the database is thrown away, as it is when the real container sleeps
 * (both tested on Windows; see TASKS.md). A forced stop, or closing the console window on Windows,
 * ends the JVM before any hook runs and leaves PostgreSQL running; the next test run or dev start
 * stops it (see {@link ZonkyDatabase}).
 */
public final class DevEngineApplication {

	private DevEngineApplication() {
	}

	public static void main(String[] args) {
		start(args, ZonkyDatabase.start(false),
				(engineArgs) -> SpringApplication.from(EngineApplication::main).run(engineArgs));
	}

	/**
	 * Starts the engine on a running database. Every step after the database started is inside the
	 * {@code try}: a failed start, whether an exception or an Error (such as a missing class),
	 * stops the database at once.
	 */
	static void start(String[] args, TestDatabase database, Consumer<String[]> engine) {
		Runnable stopDatabase = database::close;
		try {
			// Boot runs its shutdown handlers once it has closed the engine's context, so the
			// engine's connection pool closes while PostgreSQL still runs. (After a failed start,
			// the handler's second close does nothing.)
			SpringApplicationShutdownHandlers handlers = SpringApplication.getShutdownHandlers();
			handlers.add(stopDatabase);
			engine.accept(withDatabase(args, database));
			// Handlers run newest first. Registered again now, after the one Boot's logging added
			// during the start, this one runs while logging still works, so PostgreSQL's last
			// lines reach the log.
			handlers.remove(stopDatabase);
			handlers.add(stopDatabase);
		}
		catch (Throwable ex) {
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
