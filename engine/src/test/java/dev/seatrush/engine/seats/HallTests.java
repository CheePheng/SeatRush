package dev.seatrush.engine.seats;

import java.util.Arrays;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class HallTests {

	@Test
	void theStandardHallHas432SeatsInRowsAToR() {
		Hall hall = Hall.STANDARD;
		assertThat(hall.seatCount()).isEqualTo(432);
		assertThat(hall.label(1)).isEqualTo("A1");
		// ARCHITECTURE.md Section 5: row F seat 12 is seat 132.
		assertThat(hall.label(132)).isEqualTo("F12");
		assertThat(hall.row(132)).isEqualTo(5);
		assertThat(hall.number(132)).isEqualTo(12);
		assertThat(hall.label(432)).isEqualTo("R24");
		assertThat(hall.contains(0)).isFalse();
		assertThat(hall.contains(433)).isFalse();
		assertThatIllegalArgumentException().isThrownBy(() -> hall.label(433));
	}

	@Test
	void everySeatHasItsOwnRank() {
		int[] ranks = Hall.STANDARD.bestRanks();
		int[] sorted = Arrays.copyOfRange(ranks, 1, ranks.length);
		Arrays.sort(sorted);
		assertThat(sorted).containsExactly(IntStream.rangeClosed(1, 432).toArray());
	}

	@Test
	void frontAndCentreRankFirstAndTheBackCornersLast() {
		Hall hall = Hall.STANDARD;
		int[] ranks = hall.bestRanks();
		assertThat(ranks[12]).as("A12").isEqualTo(1);
		assertThat(ranks[13]).as("A13").isEqualTo(2);
		// Next: A11 and A14 in row A, then B12 and B13, which are as far from the front centre.
		assertThat(ranks[11]).isEqualTo(3);
		assertThat(ranks[14]).isEqualTo(4);
		assertThat(ranks[24 + 12]).isEqualTo(5);
		assertThat(ranks[24 + 13]).isEqualTo(6);
		assertThat(ranks[17 * 24 + 1]).as("R1").isEqualTo(431);
		assertThat(ranks[432]).as("R24").isEqualTo(432);
	}

	@Test
	void inOneRowTheMiddleSeatComesFirst() {
		int[] ranks = new Hall(1, 5).bestRanks();
		assertThat(ranks).containsExactly(0, 4, 2, 1, 3, 5);
	}

}
