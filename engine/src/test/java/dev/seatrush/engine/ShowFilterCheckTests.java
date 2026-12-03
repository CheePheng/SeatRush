package dev.seatrush.engine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import dev.seatrush.engine.ShowFilterCheck.Statement;
import dev.seatrush.engine.ShowFilterCheck.Violation;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The statement check (ARCHITECTURE.md D10): every SQL statement in the engine that uses
 * {@code :now} also filters on {@code show_id}, and the check fails on planted statements without
 * the filter.
 */
class ShowFilterCheckTests {

	/**
	 * The statements that use {@code :now}, SeatService's (M2), the pay request's lock of its hold
	 * (M3), and the gate's seat counts and the bots' snapshot of free seats (M4): the check must find
	 * these, so a reader that silently found nothing would fail. It may find more.
	 */
	private static final List<String> KNOWN = List.of(
			"SELECT count(*) FILTER (WHERE status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now)) AS free, count(*) FILTER (WHERE status = 'HELD' AND held_until_ms > :now) AS held, count(*) FILTER (WHERE status = 'SOLD') AS sold FROM seats WHERE show_id = :showId",
			"SELECT seat_id FROM seats WHERE show_id = :showId AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now)) ORDER BY best_rank",
			"SELECT seat_id FROM seats WHERE show_id = :showId AND hold_id = :holdId AND held_by = :buyerId AND status = 'HELD' AND held_until_ms > :now FOR NO KEY UPDATE",
			"UPDATE seats SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL WHERE show_id = :showId AND held_by = :buyerId AND status = 'HELD' AND held_until_ms <= :now RETURNING seat_id",
			"UPDATE seats SET status = 'HELD', hold_id = :holdId, held_by = :buyerId, held_until_ms = :now + :holdMs, hold_extensions = 0 WHERE show_id = :showId AND seat_id = :seatId AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now))",
			"UPDATE seats SET status = 'HELD', hold_id = :holdId, held_by = :buyerId, held_until_ms = :now + :holdMs, hold_extensions = 0 WHERE show_id = :showId AND seat_id = (SELECT seat_id FROM seats WHERE show_id = :showId AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now)) ORDER BY best_rank LIMIT 1 FOR UPDATE SKIP LOCKED) AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now)) RETURNING seat_id",
			"SELECT seat_id FROM seats WHERE show_id = :showId AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now)) ORDER BY best_rank LIMIT 1",
			"UPDATE seats SET held_until_ms = held_until_ms + :holdMs, hold_extensions = hold_extensions + 1 WHERE show_id = :showId AND hold_id = :holdId AND held_by = :buyerId AND status = 'HELD' AND held_until_ms > :now AND hold_extensions < :maxExtensions RETURNING held_until_ms, hold_extensions",
			"UPDATE seats SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL WHERE show_id = :showId AND seat_id = ANY (ARRAY(SELECT seat_id FROM seats WHERE show_id = :showId AND status = 'HELD' AND held_until_ms <= :now FOR UPDATE SKIP LOCKED)) AND status = 'HELD' AND held_until_ms <= :now RETURNING seat_id");

	/**
	 * Violations first, then the known statements: a statement that loses its filter fails as a
	 * violation, not as a statement the check no longer recognizes.
	 */
	@Test
	void everyStatementInTheEngineThatUsesNowFiltersOnShowId() throws Exception {
		Path sources = Path.of(System.getProperty("seatrush.main.sources", "src/main/java"));
		Path resources = Path.of(System.getProperty("seatrush.main.resources", "src/main/resources"));
		assertThat(sources.resolve("dev/seatrush/engine/seats/SeatService.java")).isRegularFile();
		assertThat(resources.resolve("db/migration")).isDirectory();
		List<Statement> statements = ShowFilterCheck.statementsUsingNow(List.of(sources, resources));
		System.out.println("statement check: " + statements.size() + " statements use :now in " + sources + " and "
				+ resources + ":");
		statements.forEach((statement) -> System.out.println("  " + statement));
		List<Violation> violations = ShowFilterCheck.violations(statements);
		assertThat(violations).isEmpty();
		System.out.println("statement check: no violations");
		assertThat(statements).extracting((statement) -> ShowFilterCheck.flat(statement.sql())).containsAll(KNOWN);
	}

	@Test
	void aPlantedStatementWithoutTheShowFilterFailsTheCheck() throws Exception {
		String source = """
				package planted;

				class Planted {

					static final String SWEEP_EVERY_SHOW = \"""
							UPDATE seats
							   SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL
							 WHERE status = 'HELD' AND held_until_ms <= :now
							RETURNING seat_id\""";

					static final String SWEEP_ONE_SHOW = \"""
							UPDATE seats
							   SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL
							 WHERE show_id = :showId AND status = 'HELD' AND held_until_ms <= :now
							RETURNING seat_id\""";

				}
				""";
		Path folder = Files.createTempDirectory(Path.of(System.getProperty("seatrush.build.dir", "target")), "planted");
		Files.writeString(folder.resolve("Planted.java"), source);
		List<Statement> statements = ShowFilterCheck.statementsUsingNow(List.of(folder));
		assertThat(statements).hasSize(2);
		List<Violation> violations = ShowFilterCheck.violations(statements);
		System.out.println("statement check on a planted statement: " + violations);
		assertThat(violations).singleElement().satisfies((violation) -> {
			assertThat(violation.statement().file()).isEqualTo("Planted.java");
			assertThat(violation.statement().line()).isEqualTo(5);
		});
	}

	@Test
	void aSubqueryWithoutTheFilterFailsEvenWhenTheStatementAroundItHasIt() {
		String sql = """
				UPDATE seats SET status = 'HELD', held_until_ms = :now + :holdMs
				 WHERE show_id = :showId
				   AND seat_id = (SELECT seat_id FROM seats
				                   WHERE (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now))
				                   ORDER BY best_rank LIMIT 1 FOR UPDATE SKIP LOCKED)""";
		assertThat(ShowFilterCheck.unfilteredScopes(sql)).singleElement().asString().startsWith("SELECT seat_id");
	}

	@Test
	void aSubquerysFilterDoesNotCountForTheStatementAroundIt() {
		String sql = """
				UPDATE seats SET status = 'FREE'
				 WHERE held_until_ms <= :now
				   AND seat_id IN (SELECT seat_id FROM seats WHERE show_id = :showId)""";
		assertThat(ShowFilterCheck.unfilteredScopes(sql)).singleElement().asString().startsWith("UPDATE seats");
	}

	/**
	 * Each branch of a set operation is a scope of its own, in a subquery too: one branch's filter
	 * does not cover another (review of M2: the branches shared one scope).
	 */
	@Test
	void eachBranchOfASetOperationNeedsItsOwnFilter() {
		for (String operation : List.of("UNION", "UNION ALL", "intersect", "EXCEPT")) {
			String sql = "SELECT seat_id FROM seats WHERE show_id = :showId AND held_until_ms <= :now\n" + operation
					+ "\nSELECT seat_id FROM seats WHERE status = 'HELD' AND held_until_ms <= :now";
			assertThat(ShowFilterCheck.unfilteredScopes(sql)).as(operation)
				.singleElement()
				.asString()
				.contains("SELECT seat_id FROM seats WHERE status = 'HELD' AND held_until_ms <= :now")
				.doesNotContain("show_id");
		}
		assertThat(ShowFilterCheck.unfilteredScopes("""
				UPDATE seats SET status = 'FREE'
				 WHERE show_id = :showId
				   AND seat_id IN (SELECT seat_id FROM seats WHERE show_id = :showId AND status = 'FREE'
				                   UNION
				                   SELECT seat_id FROM seats WHERE held_until_ms <= :now)"""))
			.singleElement()
			.asString()
			.contains("held_until_ms <= :now")
			.doesNotContain("show_id");
	}

	/** Branches that each have the filter pass, and so do branches in brackets of their own. */
	@Test
	void setOperationsWhoseBranchesEachHaveTheFilterPass() {
		assertThat(ShowFilterCheck.unfilteredScopes("""
				SELECT seat_id FROM seats WHERE show_id = :showId AND held_until_ms <= :now
				UNION ALL
				SELECT seat_id FROM seats WHERE show_id = :showId AND held_until_ms > :now""")).isEmpty();
		assertThat(ShowFilterCheck.unfilteredScopes("""
				SELECT count(*) FROM seats
				 WHERE show_id = :showId AND held_until_ms <= :now
				   AND seat_id IN ((SELECT seat_id FROM seats WHERE show_id = :showId AND held_until_ms <= :now)
				                   EXCEPT
				                   (SELECT seat_id FROM tickets WHERE show_id = :showId))""")).isEmpty();
		// Names that only contain the words are not set operations.
		assertThat(ShowFilterCheck.unfilteredScopes(
				"SELECT union_id, except_flag FROM seats WHERE show_id = :showId AND held_until_ms <= :now")).isEmpty();
	}

	/** Statements that one literal separates with {@code ;} are checked apart. */
	@Test
	void statementsSeparatedBySemicolonsAreCheckedApart() {
		assertThat(ShowFilterCheck.unfilteredScopes("""
				UPDATE seats SET status = 'FREE' WHERE show_id = :showId AND seat_id = :seatId;
				UPDATE seats SET status = 'FREE' WHERE status = 'HELD' AND held_until_ms <= :now"""))
			.singleElement()
			.asString()
			.contains("held_until_ms <= :now")
			.doesNotContain("show_id");
	}

	@Test
	void theFilterMustUseTheShowParameterAndBeInTheWhereClause() {
		assertThat(ShowFilterCheck.unfilteredScopes(
				"UPDATE seats SET status = 'FREE' WHERE show_id = :otherShowId AND held_until_ms <= :now")).hasSize(1);
		assertThat(ShowFilterCheck.unfilteredScopes(
				"UPDATE seats SET show_id = :showId WHERE held_until_ms <= :now")).hasSize(1);
		assertThat(ShowFilterCheck.unfilteredScopes(
				"UPDATE seats SET status = 'FREE' WHERE show_id = :showIds AND held_until_ms <= :now")).hasSize(1);
		assertThat(ShowFilterCheck.unfilteredScopes(
				"SELECT count(*) FROM seats s WHERE s.show_id = :showId AND s.held_until_ms <= :now")).isEmpty();
	}

	@Test
	void literalsJoinedByPlusAreOneStatement() {
		String source = """
				class Joined {
					String a = "UPDATE seats SET status = 'FREE' " + "WHERE held_until_ms <= :now";
					String b = "UPDATE seats SET status = 'FREE' WHERE show_id = :showId " // the filter
							+ "AND held_until_ms <= :now";
					String c = "UPDATE seats SET status = 'FREE' WHERE show_id = :showId " + filter + "AND x <= :now";
				}
				""";
		List<Statement> statements = ShowFilterCheck.literals("Joined.java", source);
		assertThat(statements).extracting(Statement::line).containsExactly(2, 3, 5, 5);
		List<Statement> usingNow = statements.stream().filter((s) -> ShowFilterCheck.usesNow(s.sql())).toList();
		// a has no filter; b has one; c's last literal stands alone, since a variable joins it.
		assertThat(ShowFilterCheck.violations(usingNow)).extracting((v) -> v.statement().line()).containsExactly(2, 5);
	}

	@Test
	void nowInCommentsQuotesOrLongerNamesIsNotAUse() {
		String source = """
				class Comments {
					// "UPDATE seats SET status = 'FREE' WHERE held_until_ms <= :now"
					/* "DELETE FROM seats WHERE held_until_ms <= :now" */
					char quote = '"';
					String other = "UPDATE seats SET status = 'FREE' WHERE held_until_ms <= :nowMs";
					String quoted = "SELECT ':now' AS text";
					String sqlComment = "SELECT 1 -- held_until_ms <= :now";
				}
				""";
		List<Statement> statements = ShowFilterCheck.literals("Comments.java", source);
		assertThat(statements).noneMatch((s) -> ShowFilterCheck.usesNow(s.sql()));
	}

	/** No exception for statements that only store a show time: they name it otherwise. */
	@Test
	void everyUseOfNowNeedsTheFilterEvenInAnInsert() {
		assertThat(ShowFilterCheck.unfilteredScopes(
				"INSERT INTO tickets (show_id, seat_id, issued_at_ms) VALUES (:showId, :seatId, :now)")).hasSize(1);
		assertThat(ShowFilterCheck.unfilteredScopes(
				"INSERT INTO tickets (show_id, seat_id, issued_at_ms) VALUES (:showId, :seatId, :issuedAtMs)")).isEmpty();
		assertThat(ShowFilterCheck.unfilteredScopes(
				"INSERT INTO tickets (seat_id) SELECT seat_id FROM seats WHERE held_until_ms <= :now")).hasSize(1);
		assertThat(ShowFilterCheck.unfilteredScopes("""
				INSERT INTO tickets (seat_id)
				SELECT seat_id FROM seats WHERE show_id = :showId AND held_until_ms <= :now""")).isEmpty();
	}

	@Test
	void sqlFilesAreSplitIntoStatements() {
		String sql = """
				-- a comment with :now; and a semicolon
				CREATE TABLE a (x int);

				UPDATE a SET x = 1 WHERE x <= :now;
				""";
		List<Statement> statements = ShowFilterCheck.sqlStatements("V9__planted.sql", sql);
		assertThat(statements).extracting(Statement::line).containsExactly(1, 4);
		assertThat(ShowFilterCheck.violations(statements.stream().filter((s) -> ShowFilterCheck.usesNow(s.sql())).toList()))
			.singleElement()
			.satisfies((violation) -> assertThat(violation.statement().line()).isEqualTo(4));
	}

}
