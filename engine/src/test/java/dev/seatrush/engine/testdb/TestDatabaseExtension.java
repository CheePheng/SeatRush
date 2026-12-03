package dev.seatrush.engine.testdb;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionConfigurationException;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionContext.Namespace;
import org.junit.jupiter.api.extension.TestInstanceFactoryContext;
import org.junit.jupiter.api.extension.TestInstancePreConstructCallback;

/**
 * Starts one PostgreSQL 18 for the whole test run and points Spring's DataSource at it.
 *
 * <p>The configuration parameter (or system property) {@value #SELECTOR} chooses the database:
 * {@code zonky}, the default, runs an embedded PostgreSQL 18 with no Docker; {@code testcontainers}
 * runs {@code postgres:18} in Docker, for CI. The database is kept in the root extension store,
 * so every test class of the run shares it and JUnit stops it when the run ends.
 *
 * <p>Its URL and credentials are published as {@code spring.datasource.*} system properties,
 * which Spring ranks above {@code application.properties}. They are set before any Spring test
 * context of the run is built, and they never change within a run, so cached contexts stay valid.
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
		String kind = context.getConfigurationParameter(SELECTOR).orElse("zonky");
		TestDatabase database = context.getRoot()
			.getStore(NAMESPACE)
			.computeIfAbsent(TestDatabase.class, (key) -> start(kind), TestDatabase.class);
		System.setProperty("spring.datasource.url", database.jdbcUrl());
		System.setProperty("spring.datasource.username", database.username());
		System.setProperty("spring.datasource.password", database.password());
	}

	static TestDatabase start(String kind) {
		return switch (kind) {
			case "zonky" -> ZonkyDatabase.start(true);
			case "testcontainers" -> TestcontainersDatabase.start();
			default -> throw new ExtensionConfigurationException(
					"Unknown " + SELECTOR + "=" + kind + "; use zonky (the default) or testcontainers");
		};
	}

}
