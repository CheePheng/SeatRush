package dev.seatrush.engine.testdb;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionContext.Namespace;
import org.junit.jupiter.api.extension.TestInstanceFactoryContext;
import org.junit.jupiter.api.extension.TestInstancePreConstructCallback;

/**
 * Starts one PostgreSQL 18 for the whole test run, and stops it when the run ends.
 *
 * <p>The system property {@value #SELECTOR} chooses the database: {@code zonky}, the default, runs
 * an embedded PostgreSQL 18 with no Docker; {@code testcontainers} runs {@code postgres:18} in
 * Docker, for CI. The database ({@link RunDatabase}) is kept in the root extension store, so every
 * test class of the run shares it, and JUnit closes it when the run ends: first the Spring contexts
 * built on it, then the database.
 *
 * <p>Spring contexts get its URL and credentials from {@link TestDatabaseContextCustomizerFactory},
 * not from system properties, so a context only ever sees the database if its test class asked for
 * it with {@link WithTestDatabase}.
 */
public final class TestDatabaseExtension implements BeforeAllCallback, TestInstancePreConstructCallback {

	/** Selects the database: {@code zonky} (the default) or {@code testcontainers}. */
	public static final String SELECTOR = "seatrush.test.db";

	private static final Namespace NAMESPACE = Namespace.create(TestDatabaseExtension.class);

	@Override
	public void beforeAll(ExtensionContext context) {
		ensureStarted(context);
	}

	/**
	 * With {@code @TestInstance(PER_CLASS)}, Spring builds its context while the test instance is
	 * set up, before {@code beforeAll}. This callback runs before that in either lifecycle.
	 */
	@Override
	public void preConstructTestInstance(TestInstanceFactoryContext factoryContext, ExtensionContext context) {
		ensureStarted(context);
	}

	private static void ensureStarted(ExtensionContext context) {
		context.getRoot()
			.getStore(NAMESPACE)
			.computeIfAbsent(RunDatabase.class, (key) -> RunDatabase.obtain(), RunDatabase.class);
	}

	/**
	 * The run's database, for a test that runs the engine outside Spring's test contexts and passes it
	 * the URL ({@code PackagedJarIT}, added after M5's review). The test class still needs
	 * {@link WithTestDatabase}, so that the database stops when the run ends.
	 */
	public static TestDatabase database() {
		return RunDatabase.obtain().database();
	}

}
