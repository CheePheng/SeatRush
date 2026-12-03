package dev.seatrush.engine.testdb;

import java.util.Deque;
import java.util.concurrent.ConcurrentLinkedDeque;

import org.jspecify.annotations.Nullable;

import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.annotation.DirtiesContext.HierarchyMode;
import org.springframework.test.context.CacheAwareContextLoaderDelegate;
import org.springframework.test.context.MergedContextConfiguration;
import org.springframework.test.context.cache.DefaultCacheAwareContextLoaderDelegate;

/**
 * The test run's PostgreSQL 18, and the Spring contexts built on it.
 *
 * <p>It starts on first use, from whichever side asks first: {@link TestDatabaseExtension} before
 * a test class, or {@link TestDatabaseContextCustomizerFactory} while Spring builds a context. The
 * extension keeps it in JUnit's root store, which closes it when the run ends. Closing it closes
 * those Spring contexts first, newest first, then stops the database: their connection pools (and,
 * from M2, the engine's sweepers and bots) must finish while PostgreSQL still runs.
 *
 * <p>Spring keeps test contexts in a cache that lives as long as the JVM, so the contexts are also
 * taken out of it. A later run in the same JVM (Surefire rerunning failed tests, a JUnit suite, a
 * nested launcher) starts a new database, and builds new contexts on it instead of getting these
 * closed ones back.
 */
final class RunDatabase implements AutoCloseable {

	private static final Object LOCK = new Object();

	/** The run's database while it runs. Guarded by {@link #LOCK}. */
	private static @Nullable RunDatabase current;

	private final TestDatabase database;

	private final Deque<BuiltContext> contexts = new ConcurrentLinkedDeque<>();

	RunDatabase(TestDatabase database) {
		this.database = database;
	}

	/**
	 * The run's database, started if it is not running yet. The system property
	 * {@value TestDatabaseExtension#SELECTOR} chooses which: {@code zonky} (the default) or
	 * {@code testcontainers}.
	 */
	static RunDatabase obtain() {
		synchronized (LOCK) {
			RunDatabase run = current;
			if (run == null) {
				run = new RunDatabase(start(System.getProperty(TestDatabaseExtension.SELECTOR, "zonky")));
				current = run;
			}
			return run;
		}
	}

	private static TestDatabase start(String kind) {
		return switch (kind) {
			case "zonky" -> ZonkyDatabase.start(true);
			case "testcontainers" -> TestcontainersDatabase.start();
			default -> throw new IllegalArgumentException(
					"Unknown " + TestDatabaseExtension.SELECTOR + "=" + kind + "; use zonky (the default) or testcontainers");
		};
	}

	TestDatabase database() {
		return this.database;
	}

	/**
	 * Has this context closed, and taken out of Spring's test context cache, before the database
	 * stops.
	 * @param configuration the context's key in that cache
	 */
	void closeBeforeTheDatabase(ConfigurableApplicationContext context, MergedContextConfiguration configuration) {
		this.contexts.push(new BuiltContext(context, configuration));
	}

	@Override
	public void close() {
		try {
			// The no-argument delegate works on the JVM-wide cache that Spring's test framework uses.
			CacheAwareContextLoaderDelegate springTests = new DefaultCacheAwareContextLoaderDelegate();
			// Newest first. Taking a context out of the cache closes it; closing a context that
			// Spring has already closed, or evicted, does nothing.
			for (BuiltContext built : this.contexts) {
				springTests.closeContext(built.configuration(), HierarchyMode.CURRENT_LEVEL);
				built.context().close();
			}
		}
		finally {
			synchronized (LOCK) {
				if (current == this) {
					current = null;
				}
			}
			this.database.close();
		}
	}

	private record BuiltContext(ConfigurableApplicationContext context, MergedContextConfiguration configuration) {
	}

}
