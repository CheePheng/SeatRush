package dev.seatrush.engine.testdb;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.annotation.DirtiesContext.HierarchyMode;
import org.springframework.test.context.CacheAwareContextLoaderDelegate;
import org.springframework.test.context.MergedContextConfiguration;
import org.springframework.test.context.cache.DefaultCacheAwareContextLoaderDelegate;
import org.springframework.test.context.support.AnnotationConfigContextLoader;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The end of a run: the Spring contexts built on the database close before it stops, so their
 * connection pools (and, from M2, the engine's background work) never meet a stopped database, and
 * they leave Spring's test context cache. A fake database stands in for PostgreSQL.
 */
class RunDatabaseTests {

	private final List<String> events = new CopyOnWriteArrayList<>();

	@Test
	void closesTheSpringContextsBuiltOnTheDatabaseBeforeStoppingIt() {
		RunDatabase run = new RunDatabase(new RecordingDatabase(this.events));
		run.closeBeforeTheDatabase(runningContext("first"), configurationOf(First.class));
		run.closeBeforeTheDatabase(runningContext("second"), configurationOf(Second.class));

		run.close();

		assertThat(this.events).containsExactly("second closed", "first closed", "database stopped");
	}

	/**
	 * Spring's test context cache lives as long as the JVM. A later run in the same JVM (Surefire
	 * rerunning failed tests, a JUnit suite) starts a new database and must build new contexts on
	 * it. Left in the cache, this run's closed context came back instead, and the rerun failed with
	 * "LifecycleProcessor not initialized" (M1's review). The cache here is that JVM-wide one.
	 */
	@Test
	void takesTheContextsOutOfSpringsTestContextCacheSoALaterRunBuildsNewOnes() {
		CacheAwareContextLoaderDelegate springTests = new DefaultCacheAwareContextLoaderDelegate();
		MergedContextConfiguration configuration = configurationOf(Cached.class);
		ConfigurableApplicationContext context = (ConfigurableApplicationContext) springTests.loadContext(configuration);
		RunDatabase run = new RunDatabase(new RecordingDatabase(this.events));
		run.closeBeforeTheDatabase(context, configuration);
		try {
			run.close();

			assertThat(context.isActive()).isFalse();
			assertThat(springTests.isContextLoaded(configuration)).as("still in Spring's test context cache").isFalse();
			ApplicationContext nextRuns = springTests.loadContext(configuration);
			assertThat(nextRuns).isNotSameAs(context);
			assertThat(((ConfigurableApplicationContext) nextRuns).isActive()).isTrue();
		}
		finally {
			springTests.closeContext(configuration, HierarchyMode.CURRENT_LEVEL);
		}
	}

	private ConfigurableApplicationContext runningContext(String name) {
		GenericApplicationContext context = new GenericApplicationContext();
		context.addApplicationListener((event) -> {
			if (event instanceof ContextClosedEvent) {
				this.events.add(name + " closed");
			}
		});
		context.refresh();
		return context;
	}

	private static MergedContextConfiguration configurationOf(Class<?> configurationClass) {
		return new MergedContextConfiguration(RunDatabaseTests.class, new String[0],
				new Class<?>[] { configurationClass }, new String[0], new AnnotationConfigContextLoader());
	}

	// Component classes for the configurations above: plain classes, so no scan picks them up.

	static class First {

	}

	static class Second {

	}

	static class Cached {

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
