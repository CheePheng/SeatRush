package dev.seatrush.engine;

import java.io.IOException;
import java.io.Reader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Properties;

import org.flywaydb.core.api.Location;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.migration.JavaMigration;
import org.flywaydb.core.api.resource.LoadableResource;
import org.flywaydb.core.internal.scanner.Scanner;
import org.junit.jupiter.api.Test;

import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.TypeReference;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the native image needs that the JVM does not (ARCHITECTURE.md Sections 9 and 14, found in
 * Step 2): Flyway's migrations named one by one ({@link ListedMigrations}), and the bank's JSON
 * bodies registered for binding. That the engine's Flyway uses the list is checked in
 * {@code EngineApplicationTests}; the image's smoke test in CI plays a show on both.
 */
class NativeImageTests {

	private static final String[] SQL = { ".sql" };

	@Test
	void theListNamesEveryMigrationInTheShippedLocations() throws IOException {
		Properties shipped = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
		List<String> found = new ArrayList<>();
		for (String location : shipped.getProperty("spring.flyway.locations").split(",")) {
			String folder = location.strip().replaceFirst("^classpath:", "");
			for (Resource resource : new PathMatchingResourcePatternResolver()
				.getResources("classpath*:" + folder + "/**/*")) {
				if (resource.isReadable()) {
					String url = resource.getURL().toString();
					found.add(url.substring(url.lastIndexOf(folder + "/")));
				}
			}
		}
		assertThat(found).containsExactlyInAnyOrderElementsOf(ListedMigrations.NAMES);
	}

	@Test
	void theListFindsTheMigrationsWhereNoFolderCanBeListed() throws IOException {
		// As in the native image: a file can be read by its name, a folder cannot be listed.
		ClassLoader filesOnly = new ClassLoader(getClass().getClassLoader()) {

			@Override
			public URL getResource(String name) {
				return name.endsWith(".sql") ? super.getResource(name) : null;
			}

			@Override
			public Enumeration<URL> getResources(String name) throws IOException {
				return name.endsWith(".sql") ? super.getResources(name) : Collections.emptyEnumeration();
			}

		};
		FluentConfiguration flywayDefaults = new FluentConfiguration(filesOnly).locations("classpath:db/migration",
				"classpath:db/bank");
		Scanner<JavaMigration> scanner = new Scanner<>(JavaMigration.class, flywayDefaults,
				new Location[] { new Location("classpath:db/migration"), new Location("classpath:db/bank") });
		assertThat(scanner.getResources("V", SQL)).as("Flyway's own scan finds nothing there").isEmpty();

		ListedMigrations listed = new ListedMigrations(filesOnly, StandardCharsets.UTF_8);
		Collection<LoadableResource> versioned = listed.getResources("V", SQL);
		assertThat(versioned).extracting(LoadableResource::getFilename)
			.containsExactlyInAnyOrder("V1__baseline.sql", "V2__shows_buyers_seats_tickets.sql", "V3__payments.sql",
					"V4__pretend_bank.sql", "V5__payments_retry_found_charge.sql",
					"V6__outcomes_and_show_results.sql");
		for (LoadableResource resource : versioned) {
			try (Reader reader = resource.read()) {
				assertThat(reader.read()).as(resource.getAbsolutePath()).isNotEqualTo(-1);
			}
		}
		assertThat(listed.getResources("R", SQL)).isEmpty();
		assertThat(listed.getResources("V", new String[] { ".java" })).isEmpty();
		assertThat(listed.getResource("db/bank/V4__pretend_bank.sql")).isNotNull();
		assertThat(listed.getResource("db/bank/V9__missing.sql")).isNull();
	}

	@Test
	void theBanksJsonBodiesAreRegisteredForBinding() throws ClassNotFoundException {
		ClassLoader loader = getClass().getClassLoader();
		RuntimeHints hints = new RuntimeHints();
		new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints,
				Class.forName("dev.seatrush.engine.payments.BankClient", false, loader),
				Class.forName("dev.seatrush.engine.bank.PretendBankOutbox", false, loader),
				Class.forName("dev.seatrush.engine.bank.PretendBankController", false, loader));
		for (String type : List.of("dev.seatrush.engine.payments.BankClient$ChargeBody",
				"dev.seatrush.engine.payments.BankCharge", "dev.seatrush.engine.payments.BankRefund",
				"dev.seatrush.engine.payments.BankClient$PayerCharges", "dev.seatrush.engine.bank.PretendBankOutbox$Event",
				"dev.seatrush.engine.bank.PretendBankController$ChargeAnswer",
				"dev.seatrush.engine.bank.PretendBankController$RefundAnswer",
				"dev.seatrush.engine.bank.PretendBankController$BankProblem")) {
			assertThat(RuntimeHintsPredicates.reflection().onType(TypeReference.of(type))).as(type).accepts(hints);
		}
	}

}
