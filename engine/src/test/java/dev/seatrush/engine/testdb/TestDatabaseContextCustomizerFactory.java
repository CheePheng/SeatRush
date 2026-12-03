package dev.seatrush.engine.testdb;

import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.context.ContextConfigurationAttributes;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextCustomizerFactory;
import org.springframework.test.context.MergedContextConfiguration;
import org.springframework.test.context.TestContextAnnotationUtils;

/**
 * The Spring side of {@link WithTestDatabase}, registered in {@code META-INF/spring.factories}.
 *
 * <p>A test class annotated with {@code @WithTestDatabase} (itself or a class it is nested in)
 * gets a customizer that points its context's DataSource at the run's database and has the context
 * closed, and taken out of Spring's test context cache, before that database stops
 * ({@link RunDatabase}).
 *
 * <p>A {@code @SpringBootTest} class without it is refused before its context is built. Every such
 * class in this project needs the database, and without this check it would pass or fail
 * depending on which test classes ran before it.
 */
public final class TestDatabaseContextCustomizerFactory implements ContextCustomizerFactory {

	@Override
	public @Nullable ContextCustomizer createContextCustomizer(Class<?> testClass,
			List<ContextConfigurationAttributes> configAttributes) {
		if (TestContextAnnotationUtils.hasAnnotation(testClass, WithTestDatabase.class)) {
			return new TestDatabaseContextCustomizer();
		}
		if (TestContextAnnotationUtils.hasAnnotation(testClass, SpringBootTest.class)) {
			throw new IllegalStateException(testClass.getName() + " is a @SpringBootTest without @WithTestDatabase. "
					+ "Annotate it with @WithTestDatabase, so that it runs on the test run's PostgreSQL 18.");
		}
		return null;
	}

	/** Every instance equals every other, so that contexts stay cached across test classes. */
	private static final class TestDatabaseContextCustomizer implements ContextCustomizer {

		@Override
		public void customizeContext(ConfigurableApplicationContext context, MergedContextConfiguration mergedConfig) {
			RunDatabase run = RunDatabase.obtain();
			TestDatabase database = run.database();
			context.getEnvironment()
				.getPropertySources()
				.addFirst(new MapPropertySource("seatrush-test-database",
						Map.of("spring.datasource.url", database.jdbcUrl(), "spring.datasource.username",
								database.username(), "spring.datasource.password", database.password())));
			run.closeBeforeTheDatabase(context, mergedConfig);
		}

		@Override
		public boolean equals(@Nullable Object other) {
			return other != null && other.getClass() == getClass();
		}

		@Override
		public int hashCode() {
			return getClass().hashCode();
		}

	}

}
