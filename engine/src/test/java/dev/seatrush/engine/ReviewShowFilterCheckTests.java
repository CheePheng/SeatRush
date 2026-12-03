package dev.seatrush.engine;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of M2: the statement check (ARCHITECTURE.md D10, 6.3) checks a statement "scope by scope",
 * where a scope is the statement or a bracketed subquery. The branches of a {@code UNION} are not in
 * brackets, so they share one scope, and one branch's show filter covers another branch that uses
 * {@code :now} without one.
 */
class ReviewShowFilterCheckTests {

	@Test
	void aUnionBranchThatUsesNowWithoutTheShowFilterFailsTheCheck() {
		String sql = """
				SELECT seat_id FROM seats WHERE show_id = :showId AND status = 'FREE'
				UNION ALL
				SELECT seat_id FROM seats WHERE status = 'HELD' AND held_until_ms <= :now""";
		assertThat(ShowFilterCheck.usesNow(sql)).isTrue();
		assertThat(ShowFilterCheck.unfilteredScopes(sql))
			.as("the second branch reads every show's seats at this show's time")
			.isNotEmpty();
	}

}
