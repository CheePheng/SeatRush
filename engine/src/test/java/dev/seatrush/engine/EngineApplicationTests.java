package dev.seatrush.engine;

import java.util.List;

import dev.seatrush.engine.testdb.WithTestDatabase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

@WithTestDatabase
@SpringBootTest
class EngineApplicationTests {

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private Flyway flyway;

	@Test
	void contextLoads() {
	}

	@Test
	void flywayTakesTheListedMigrationsAndScansForNone() {
		// The native image cannot list a classpath folder (ListedMigrations, NativeImageTests).
		assertThat(this.flyway.getConfiguration().getResourceProvider()).isInstanceOf(ListedMigrations.class);
		assertThat(this.flyway.getConfiguration().getJavaMigrationClassProvider().getClasses()).isEmpty();
	}

	@Test
	void runsOnPostgreSql18() {
		String version = this.jdbc.sql("SELECT version()").query(String.class).single();
		System.out.println("SELECT version() = " + version);
		assertThat(version).startsWith("PostgreSQL 18");
	}

	@Test
	void storesTextAsUtf8() {
		// initdb takes the machine's locale (a Windows code page on Windows); the encoding must
		// still be UTF-8, as on the production PostgreSQL.
		assertThat(this.jdbc.sql("SHOW server_encoding").query(String.class).single()).isEqualTo("UTF8");
	}

	@Test
	void flywayAppliedEveryMigrationInOrder() {
		List<String> applied = this.jdbc.sql("""
				SELECT version FROM flyway_schema_history
				WHERE success AND version IS NOT NULL
				ORDER BY installed_rank""").query(String.class).list();
		// V1 to V3 from db/migration; V4, Pretend Bank's schema, from db/bank; V5 (a payment column, from
		// M3's second review) and V6 (outcomes and show results, M4) from db/migration.
		assertThat(applied).containsExactly("1", "2", "3", "4", "5", "6");
		String note = this.jdbc.sql("SELECT note FROM schema_baseline WHERE id = 1").query(String.class).single();
		assertThat(note).isEqualTo("Seat Rush engine schema");
		List<String> tables = this.jdbc.sql("""
				SELECT table_name FROM information_schema.tables
				WHERE table_schema = 'public'
				  AND table_name IN ('shows', 'buyers', 'seats', 'tickets', 'payments', 'payment_events', 'refunds',
				                     'idempotency_records', 'show_results')
				ORDER BY table_name""").query(String.class).list();
		assertThat(tables).containsExactly("buyers", "idempotency_records", "payment_events", "payments", "refunds",
				"seats", "show_results", "shows", "tickets");
		List<String> bank = this.jdbc.sql("""
				SELECT table_name FROM information_schema.tables WHERE table_schema = 'bank' ORDER BY table_name""")
			.query(String.class)
			.list();
		assertThat(bank).containsExactly("charges", "outbox", "refunds");
	}

}
