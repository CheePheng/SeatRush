package dev.seatrush.engine;

import java.util.concurrent.atomic.AtomicReference;

import dev.seatrush.engine.testdb.TestDatabase;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The dev engine's start-up step, with a fake database and a fake engine: no PostgreSQL and no
 * Spring context are started.
 */
class DevEngineApplicationTests {

	@Test
	void aStartThatFailsWithAnErrorStillStopsTheDatabase() {
		FakeDatabase database = new FakeDatabase();
		NoClassDefFoundError missingClass = new NoClassDefFoundError("org/springframework/boot/SpringApplication");

		assertThatThrownBy(() -> DevEngineApplication.start(new String[0], database, (args) -> {
			throw missingClass;
		})).isSameAs(missingClass);
		assertThat(database.closed).isTrue();
	}

	@Test
	void aStartThatFailsWithAnExceptionStillStopsTheDatabase() {
		FakeDatabase database = new FakeDatabase();
		IllegalStateException failure = new IllegalStateException("Port 8080 was already in use");

		assertThatThrownBy(() -> DevEngineApplication.start(new String[0], database, (args) -> {
			throw failure;
		})).isSameAs(failure);
		assertThat(database.closed).isTrue();
	}

	@Test
	void theEngineGetsItsArgumentsAndTheDatabaseAndLeavesSpringsShutdownHookOn() {
		FakeDatabase database = new FakeDatabase();
		AtomicReference<String[]> received = new AtomicReference<>();

		DevEngineApplication.start(new String[] { "--server.port=18080" }, database, received::set);

		// No --spring.main.register-shutdown-hook=false: Boot's hook closes the engine, then stops
		// the database.
		assertThat(received.get()).containsExactly("--server.port=18080",
				"--spring.datasource.url=jdbc:postgresql://localhost:1/fake", "--spring.datasource.username=fake",
				"--spring.datasource.password=");
		assertThat(database.closed).isFalse();
	}

	private static final class FakeDatabase implements TestDatabase {

		private volatile boolean closed;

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
		public void close() {
			this.closed = true;
		}

	}

}
