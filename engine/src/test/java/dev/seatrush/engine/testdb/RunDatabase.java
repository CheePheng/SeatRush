package dev.seatrush.engine.testdb;

import java.util.Deque;
import java.util.concurrent.ConcurrentLinkedDeque;

import org.jspecify.annotations.Nullable;

import org.springframework.context.ConfigurableApplicationContext;

/**
 * The test run's PostgreSQL 18, and the Spring contexts built on it.
 *
 * <p>It starts on first use, from whichever side asks first: {@link TestDatabaseExtension} before
 * a test class, or {@link TestDatabaseContextCustomizerFactory} while Spring builds a context. The
 * extension keeps it in JUnit's root store, which closes it when the run ends. Closing it closes
 * those Spring contexts first, newest first, then stops the database: Spring keeps test contexts
 * cached until the JVM exits, and their connection pools (and, from M2, the engine's sweepers and
 * bots) must finish while PostgreSQL still runs.
 */
final class RunDatabase implements AutoCloseable {

	private static final Object LOCK = new Object();

	/** The run's database while it runs. Guarded by {@link #LOCK}. */
	private static @Nullable RunDatabase current;

	private final TestDatabase database;

	private final Deque<ConfigurableApplicationContext> contexts = new ConcurrentLinkedDeque<>();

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

	/** Has this context closed before the database stops. */
	void closeBeforeTheDatabase(ConfigurableApplicationContext context) {
		this.contexts.push(context);
	}

	@Override
	public void close() {
		try {
			// Newest first; closing a context that Spring has already closed does nothing.
			for (ConfigurableApplicationContext context : this.contexts) {
				context.close();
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

}
