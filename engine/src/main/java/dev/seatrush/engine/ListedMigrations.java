package dev.seatrush.engine;

import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

import org.flywaydb.core.api.Location;
import org.flywaydb.core.api.ResourceProvider;
import org.flywaydb.core.api.resource.LoadableResource;
import org.flywaydb.core.internal.resource.classpath.ClassPathResource;
import org.jspecify.annotations.Nullable;

/**
 * Flyway's migrations, named one by one rather than found by listing their folders (ARCHITECTURE.md
 * Section 9, found in Step 2). The native image cannot list a classpath folder: in its smoke test
 * of 2026-12-09, Flyway and Spring Boot's native resource provider found no migration in
 * {@code db/migration} or {@code db/bank} (GraalVM 25 names them {@code resource:/10!/db/migration}),
 * so the engine started on an empty schema and the first show request failed. A file loaded by its
 * name works in the image as on the JVM. {@code NativeImageTests} checks the list against the
 * folders of {@code spring.flyway.locations}, so a migration added there and not here fails a test.
 */
final class ListedMigrations implements ResourceProvider {

	/** Every migration, by its name on the classpath. */
	static final List<String> NAMES = List.of(
			"db/migration/V1__baseline.sql",
			"db/migration/V2__shows_buyers_seats_tickets.sql",
			"db/migration/V3__payments.sql",
			"db/bank/V4__pretend_bank.sql",
			"db/migration/V5__payments_retry_found_charge.sql",
			"db/migration/V6__outcomes_and_show_results.sql");

	private final List<LoadableResource> resources;

	ListedMigrations(ClassLoader classLoader, Charset encoding) {
		this.resources = NAMES.stream()
			.map((name) -> (LoadableResource) new ClassPathResource(
					new Location("classpath:" + name.substring(0, name.lastIndexOf('/'))), name, classLoader,
					encoding))
			.toList();
	}

	@Override
	public @Nullable LoadableResource getResource(String name) {
		return this.resources.stream()
			.filter((resource) -> resource.getAbsolutePath().equals(name))
			.findFirst()
			.orElse(null);
	}

	@Override
	public Collection<LoadableResource> getResources(String prefix, String[] suffixes) {
		return this.resources.stream()
			.filter((resource) -> resource.getFilename().startsWith(prefix)
					&& Arrays.stream(suffixes).anyMatch(resource.getFilename()::endsWith))
			.toList();
	}

}
