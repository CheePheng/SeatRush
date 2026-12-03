package dev.seatrush.engine.seats;

import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.seatrush.engine.seats.TestShows.TestShow;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import dev.seatrush.engine.show.WallClock;
import dev.seatrush.engine.testdb.WithTestDatabase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A checker that cannot fail proves nothing (ARCHITECTURE.md 6.5). The seat check is run against a
 * deliberately broken booking path ({@link BrokenBooking}) on a test-only copy of the schema, made
 * by the same Flyway migrations, without the two protections the broken path would otherwise meet:
 * {@code tickets_one_per_seat} (layer 2) and the seat row's {@code seats_fields_match_status}
 * check. The check must report seats with two tickets. The same steps on the engine's path, on the
 * real schema, sell each seat once.
 */
@WithTestDatabase
@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CheckerMustFailTests {

	/** Removed from the test-only copy, and from nothing else. */
	private static final List<String> REMOVED = List.of("tickets_one_per_seat", "seats_fields_match_status");

	@Autowired
	private DataSource dataSource;

	@Autowired
	private ShowStore shows;

	@Autowired
	private SeatService seats;

	@Autowired
	private SeatCheck check;

	@Autowired
	private JdbcClient jdbc;

	private String schema;

	private HikariDataSource brokenDataSource;

	private ShowStore brokenShows;

	private SeatService brokenSeats;

	private SeatCheck brokenCheck;

	private BrokenBooking broken;

	@BeforeAll
	void createTheBrokenSchema() throws SQLException {
		HikariDataSource main = this.dataSource.unwrap(HikariDataSource.class);
		this.schema = "broken_" + HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
		Flyway.configure()
			.dataSource(main.getJdbcUrl(), main.getUsername(), main.getPassword())
			.schemas(this.schema)
			.locations("classpath:db/migration")
			.load()
			.migrate();
		this.jdbc.sql("ALTER TABLE " + this.schema + ".tickets DROP CONSTRAINT tickets_one_per_seat").update();
		this.jdbc.sql("ALTER TABLE " + this.schema + ".seats DROP CONSTRAINT seats_fields_match_status").update();
		HikariConfig config = new HikariConfig();
		String url = main.getJdbcUrl();
		config.setJdbcUrl(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + this.schema);
		config.setUsername(main.getUsername());
		config.setPassword(main.getPassword());
		config.setMaximumPoolSize(10);
		config.setPoolName("broken-schema");
		this.brokenDataSource = new HikariDataSource(config);
		JdbcClient brokenJdbc = JdbcClient.create(this.brokenDataSource);
		TransactionTemplate brokenTransactions = new TransactionTemplate(new JdbcTransactionManager(this.brokenDataSource));
		this.brokenShows = new ShowStore(brokenJdbc);
		this.brokenSeats = new SeatService(brokenJdbc, brokenTransactions);
		this.brokenCheck = new SeatCheck(brokenJdbc);
		this.broken = new BrokenBooking(brokenJdbc, brokenTransactions);
	}

	@AfterAll
	void closeTheBrokenSchemasPool() {
		this.brokenDataSource.close();
	}

	@Test
	void theCopyLacksExactlyTheRemovedConstraints() {
		assertThat(constraints("public")).containsAll(REMOVED);
		List<String> copy = constraints(this.schema);
		assertThat(copy).doesNotContainAnyElementsOf(REMOVED);
		List<String> expected = constraints("public").stream().filter((name) -> !REMOVED.contains(name)).toList();
		assertThat(copy).containsExactlyInAnyOrderElementsOf(expected);
	}

	/** Two buyers hold the same seat, and both pay: the broken path issues two tickets for it. */
	@Test
	void theBrokenPathSellsASeatTwiceAndTheCheckReportsIt() {
		TestShow show = TestShows.create(this.brokenShows, this.brokenSeats, new Hall(1, 3),
				new ShowClock(new ManualWallClock()), SeatSettings.STANDARD, 2);
		HoldOutcome.Held first = held(this.broken.hold(show.seats(), show.buyer(0), 2, false));
		HoldOutcome.Held second = held(this.broken.hold(show.seats(), show.buyer(1), 2, false));
		this.broken.sell(show.seats(), first.holdId(), 2, show.buyer(0),
				this.broken.payment(show.seats(), show.buyer(0), first.holdId(), 2));
		this.broken.sell(show.seats(), second.holdId(), 2, show.buyer(1),
				this.broken.payment(show.seats(), show.buyer(1), second.holdId(), 2));
		SeatCheckResult result = this.brokenCheck.check(show.id(), 0);
		System.out.println("checker-must-fail, two buyers on one seat (broken path): " + result);
		assertThat(result.seatsWithTwoTickets()).isEqualTo(1);
		assertThat(result.seatLedgerMismatches()).isEqualTo(1);
		assertThat(result.clean()).isFalse();
	}

	/** The same steps on the engine's path and the real schema: one ticket, a clean check. */
	@Test
	void theEnginesPathSellsTheSameSeatOnce() {
		TestShow show = TestShows.create(this.shows, this.seats, new Hall(1, 3), new ShowClock(new ManualWallClock()),
				SeatSettings.STANDARD, 2);
		HoldOutcome.Held first = held(this.seats.hold(show.seats(), show.buyer(0), 2, false));
		assertThat(this.seats.hold(show.seats(), show.buyer(1), 2, false)).isInstanceOf(HoldOutcome.SeatTaken.class);
		UUID payment = TestShows.standInPayment(this.jdbc, show.id(), show.buyer(0), first.holdId(), 2);
		assertThat(this.seats.sell(show.seats(), first.holdId(), 2, show.buyer(0), payment)).isInstanceOf(Sale.Sold.class);
		// Buyer 1 never got a hold; a sale with any hold id finds nothing to sell.
		assertThat(this.seats.sell(show.seats(), UUID.randomUUID(), 2, show.buyer(1), UUID.randomUUID()))
			.isInstanceOf(Sale.HoldGone.class);
		SeatCheckResult result = this.check.check(show.seats());
		assertThat(result).isEqualTo(new SeatCheckResult(1, 0, 0, 0, 0));
	}

	/**
	 * The concurrency test's crowd (seed 1) on the broken path: every hold succeeds, so more tickets
	 * are sold than there are seats, and by counting alone some seat has two.
	 */
	@Test
	void theConcurrencyTestsCrowdOnTheBrokenPathSellsSeatsTwiceAndTheCheckReportsThem() throws Exception {
		TestShow show = TestShows.create(this.brokenShows, this.brokenSeats, SeatConcurrencyTests.HALL,
				new ShowClock(WallClock.system()), SeatConcurrencyTests.SETTINGS, SeatConcurrencyTests.BUYERS);
		Crowd.Tally tally = Crowd.run(show.seats(), show.buyers(), this.broken, 1);
		SeatCheckResult result = this.brokenCheck.check(show.id(), 0);
		System.out.println("checker-must-fail, the crowd of seed 1 (broken path): " + result + " | " + tally);
		assertThat(result.sold()).isGreaterThan(SeatConcurrencyTests.HALL.seatCount());
		assertThat(result.seatsWithTwoTickets()).isPositive();
		assertThat(result.seatLedgerMismatches()).isPositive();
	}

	private List<String> constraints(String schema) {
		return this.jdbc.sql("""
				SELECT c.conname FROM pg_constraint c JOIN pg_namespace n ON n.oid = c.connamespace
				 WHERE n.nspname = :schema
				UNION ALL
				SELECT i.indexname FROM pg_indexes i
				 WHERE i.schemaname = :schema
				   AND NOT EXISTS (SELECT 1 FROM pg_constraint c JOIN pg_namespace n ON n.oid = c.connamespace
				                    WHERE n.nspname = :schema AND c.conname = i.indexname)""")
			.param("schema", schema)
			.query(String.class)
			.list()
			.stream()
			.filter((name) -> !name.startsWith("flyway_schema_history"))
			.toList();
	}

	private static HoldOutcome.Held held(HoldOutcome outcome) {
		assertThat(outcome).isInstanceOf(HoldOutcome.Held.class);
		return (HoldOutcome.Held) outcome;
	}

}
