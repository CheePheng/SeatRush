package dev.seatrush.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import dev.seatrush.engine.testdb.TestDatabase;
import org.junit.jupiter.api.Test;

import org.springframework.boot.SpringApplicationShutdownHandlers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The dev engine's start and stop, with a fake database, a fake engine and a stand-in for Spring
 * Boot's shutdown handlers: no PostgreSQL and no Spring context are started.
 */
class DevEngineApplicationTests {

	private final List<String> events = new CopyOnWriteArrayList<>();

	private final FakeDatabase database = new FakeDatabase(this.events);

	private final BootShutdownHandlers shutdownHandlers = new BootShutdownHandlers();

	@Test
	void theEngineGetsItsArgumentsAndTheDatabase() {
		AtomicReference<String[]> received = new AtomicReference<>();

		DevEngineApplication.start(new String[] { "--server.port=18080" }, this.database, received::set,
				this.shutdownHandlers);

		// No --spring.main.register-shutdown-hook=false: Boot's own hook is what runs the handlers.
		assertThat(received.get()).containsExactly("--server.port=18080",
				"--spring.datasource.url=jdbc:postgresql://localhost:1/fake", "--spring.datasource.username=fake",
				"--spring.datasource.password=");
		assertThat(this.events).isEmpty();
	}

	/** Ctrl+C on a running dev engine. Without the handler, PostgreSQL would keep running. */
	@Test
	void aNormalShutdownStopsTheDatabase() {
		DevEngineApplication.start(new String[0], this.database, (args) -> {
		}, this.shutdownHandlers);

		this.shutdownHandlers.runAsTheJvmShutsDown();

		assertThat(this.events).containsExactly("database stopped");
	}

	/**
	 * Boot's logging adds a handler while the engine starts, which stops logging. The database
	 * stops before it, so PostgreSQL's last lines reach the log.
	 */
	@Test
	void theDatabaseStopsBeforeTheHandlersAddedWhileTheEngineStarted() {
		DevEngineApplication.start(new String[0], this.database,
				(args) -> this.shutdownHandlers.add(() -> this.events.add("logging stopped")), this.shutdownHandlers);

		this.shutdownHandlers.runAsTheJvmShutsDown();

		assertThat(this.events).containsExactly("database stopped", "logging stopped");
	}

	/**
	 * Ctrl+C while the engine starts (while Flyway runs, say). The handlers stop the database then,
	 * during the shutdown, rather than the main thread afterwards, which the JVM may not wait for.
	 * (The start then fails, as Boot refuses new handlers once the shutdown has begun.)
	 */
	@Test
	void aShutdownWhileTheEngineStartsStopsTheDatabase() {
		catchThrowable(() -> DevEngineApplication.start(new String[0], this.database, (args) -> {
			this.shutdownHandlers.runAsTheJvmShutsDown();
			this.events.add("engine start returned");
		}, this.shutdownHandlers));

		assertThat(this.events).containsExactly("database stopped", "engine start returned");
	}

	@Test
	void aStartThatFailsWithAnErrorStillStopsTheDatabase() {
		NoClassDefFoundError missingClass = new NoClassDefFoundError("org/springframework/boot/SpringApplication");

		assertThatThrownBy(() -> DevEngineApplication.start(new String[0], this.database, (args) -> {
			throw missingClass;
		}, this.shutdownHandlers)).isSameAs(missingClass);
		assertThat(this.events).containsExactly("database stopped");
	}

	@Test
	void aStartThatFailsWithAnExceptionStillStopsTheDatabase() {
		IllegalStateException failure = new IllegalStateException("Port 8080 was already in use");

		assertThatThrownBy(() -> DevEngineApplication.start(new String[0], this.database, (args) -> {
			throw failure;
		}, this.shutdownHandlers)).isSameAs(failure);
		assertThat(this.events).containsExactly("database stopped");
	}

	/**
	 * Boot's shutdown handlers, kept and run as Spring Boot 4.2's {@code SpringApplicationShutdownHook}
	 * does: told apart by identity and kept in the order they were added; run newest first when the
	 * JVM shuts down normally (Ctrl+C included), after Boot has closed its contexts; and no adding or
	 * removing once the shutdown has begun.
	 */
	private static final class BootShutdownHandlers implements SpringApplicationShutdownHandlers {

		private final List<Runnable> handlers = new ArrayList<>();

		private boolean inProgress;

		@Override
		public void add(Runnable action) {
			refuseDuringTheShutdown();
			if (this.handlers.stream().noneMatch((handler) -> handler == action)) {
				this.handlers.add(action);
			}
		}

		@Override
		public void remove(Runnable action) {
			refuseDuringTheShutdown();
			this.handlers.removeIf((handler) -> handler == action);
		}

		void runAsTheJvmShutsDown() {
			this.inProgress = true;
			List<Runnable> newestFirst = new ArrayList<>(this.handlers);
			Collections.reverse(newestFirst);
			newestFirst.forEach(Runnable::run);
		}

		private void refuseDuringTheShutdown() {
			if (this.inProgress) {
				throw new IllegalStateException("Shutdown in progress");
			}
		}

	}

	/** Records its first close only: closing it again does nothing, as with {@code ZonkyDatabase}. */
	private static final class FakeDatabase implements TestDatabase {

		private final List<String> events;

		private boolean closed;

		FakeDatabase(List<String> events) {
			this.events = events;
		}

		@Override
		public String kind() {
			return "fake";
		}

		@Override
		public String jdbcUrl() {
			return "jdbc:postgresql://localhost:1/fake";
		}

		@Override
		public String username() {
			return "fake";
		}

		@Override
		public String password() {
			return "";
		}

		@Override
		public synchronized void close() {
			if (!this.closed) {
				this.closed = true;
				this.events.add("database stopped");
			}
		}

	}

}
