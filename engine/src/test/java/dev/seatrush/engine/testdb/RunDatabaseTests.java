package dev.seatrush.engine.testdb;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The end of a run: the Spring contexts built on the database close before it stops, so their
 * connection pools (and, from M2, the engine's background work) never meet a stopped database. A
 * fake database stands in for PostgreSQL.
 */
class RunDatabaseTests {

	@Test
	void closesTheSpringContextsBuiltOnTheDatabaseBeforeStoppingIt() {
		List<String> events = new CopyOnWriteArrayList<>();
		RunDatabase run = new RunDatabase(new RecordingDatabase(events));
		run.closeBeforeTheDatabase(runningContext("first", events));
		run.closeBeforeTheDatabase(runningContext("second", events));

		run.close();

		assertThat(events).containsExactly("second closed", "first closed", "database stopped");
	}

	private static ConfigurableApplicationContext runningContext(String name, List<String> events) {
		GenericApplicationContext context = new GenericApplicationContext();
		context.addApplicationListener((event) -> {
			if (event instanceof ContextClosedEvent) {
				events.add(name + " closed");
			}
		});
		context.refresh();
		return context;
	}

	private record RecordingDatabase(List<String> events) implements TestDatabase {

		@Override
		public String kind() {
			return "recording";
		}

		@Override
		public String jdbcUrl() {
			return "jdbc:postgresql://localhost:1/none";
		}

		@Override
		public String username() {
			return "none";
		}

		@Override
		public String password() {
			return "";
		}

		@Override
		public void close() {
			this.events.add("database stopped");
		}

	}

}
