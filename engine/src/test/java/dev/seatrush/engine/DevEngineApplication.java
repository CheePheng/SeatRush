package dev.seatrush.engine;

import java.util.ArrayList;
import java.util.List;

import dev.seatrush.engine.testdb.TestDatabase;
import dev.seatrush.engine.testdb.ZonkyDatabase;

import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The engine for local development. {@code .\mvnw.cmd spring-boot:test-run} starts this class: an
 * embedded PostgreSQL 18 (zonky, no Docker), then the engine on its usual ports, the API on 8080
 * and the management server on 8081. Other ports: add
 * {@code "-Dspring-boot.run.arguments=--server.port=18080"}, for example.
 *
 * <p>Ctrl+C stops both, and the database is thrown away, as it is when the real container sleeps.
 * A forced stop, or closing the console window on Windows, ends the JVM before this shutdown hook
 * runs and leaves PostgreSQL running; the next test run or dev start stops it (see
 * {@link ZonkyDatabase}).
 */
public final class DevEngineApplication {

	private DevEngineApplication() {
	}

	public static void main(String[] args) {
		ZonkyDatabase database = ZonkyDatabase.start(false);
		try {
			ConfigurableApplicationContext context = SpringApplication.from(EngineApplication::main)
				.run(withDatabase(args, database))
				.getApplicationContext();
			// One hook, in this order, so the engine's pool closes while PostgreSQL still runs.
			Runtime.getRuntime().addShutdownHook(new Thread(() -> {
				context.close();
				database.close();
			}, "dev-engine-stop"));
		}
		catch (RuntimeException ex) {
			database.close();
			throw ex;
		}
	}

	private static String[] withDatabase(String[] args, TestDatabase database) {
		List<String> all = new ArrayList<>(List.of(args));
		all.add("--spring.datasource.url=" + database.jdbcUrl());
		all.add("--spring.datasource.username=" + database.username());
		all.add("--spring.datasource.password=" + database.password());
		// The hook above closes the engine; Spring's own hook would race PostgreSQL's stop.
		all.add("--spring.main.register-shutdown-hook=false");
		return all.toArray(String[]::new);
	}

}
