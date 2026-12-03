package dev.seatrush.engine.seats;

import java.util.Arrays;
import java.util.Comparator;
import java.util.stream.IntStream;

import dev.seatrush.engine.show.ShowSettings;

/**
 * The seats of a show: rows of equal length, row A at the front. Seat ids run from 1, row by row:
 * row A seat 1 is 1, row B seat 1 is {@code seatsPerRow + 1} (ARCHITECTURE.md Section 5).
 *
 * <p>Each seat also has a rank, 1 for the best: front and centre first. A seat's distance from the
 * front centre counts one row back the same as one seat further from the middle of the row; ties go
 * to the front row, then to the lower seat number. The next-best fallback (6.3) and the suggested
 * seat take the free seat with the lowest rank.
 * @param rows how many rows, at most 26 (A to Z)
 * @param seatsPerRow seats in each row
 */
public record Hall(int rows, int seatsPerRow) {

	/**
	 * Ninefold Hall: 18 rows (A to R) of 24, 432 seats (Section 15), from
	 * {@code shared/show-settings.json} since M4.
	 */
	public static final Hall STANDARD = from(ShowSettings.standard());

	private static final String[] BLOCK_DEPTHS = { "Front", "Middle", "Back" };

	private static final String[] BLOCK_SIDES = { "left", "centre", "right" };

	public Hall {
		if (rows < 1 || rows > 26) {
			throw new IllegalArgumentException("A hall has 1 to 26 rows, not " + rows);
		}
		if (seatsPerRow < 1) {
			throw new IllegalArgumentException("A row has at least one seat, not " + seatsPerRow);
		}
	}

	/** The hall of these show settings. */
	public static Hall from(ShowSettings settings) {
		return new Hall(settings.hall().rows(), settings.hall().seatsPerRow());
	}

	public int seatCount() {
		return this.rows * this.seatsPerRow;
	}

	public boolean contains(int seatId) {
		return seatId >= 1 && seatId <= seatCount();
	}

	/** The seat's row, 0 for row A. */
	public int row(int seatId) {
		check(seatId);
		return (seatId - 1) / this.seatsPerRow;
	}

	/** The seat's number in its row, from 1. */
	public int number(int seatId) {
		check(seatId);
		return (seatId - 1) % this.seatsPerRow + 1;
	}

	/** The seat's row letter, A for the front row. */
	public char rowLetter(int seatId) {
		return (char) ('A' + row(seatId));
	}

	/** The row letter and number, such as {@code F12} for seat 132 of the standard hall. */
	public String label(int seatId) {
		return String.valueOf(rowLetter(seatId)) + number(seatId);
	}

	/**
	 * The seat's block, printed on its ticket: the rows in thirds (front, middle, back) and each row
	 * in thirds (left, centre, right). In the standard hall these are the nine blocks of Section 15,
	 * rows A-F, G-L and M-R and seats 1-8, 9-16 and 17-24: seat 132 (F12) is in "Front centre".
	 */
	public String block(int seatId) {
		int depth = row(seatId) * 3 / this.rows;
		int side = (number(seatId) - 1) * 3 / this.seatsPerRow;
		return BLOCK_DEPTHS[depth] + " " + BLOCK_SIDES[side];
	}

	/**
	 * Every seat's rank, 1 for the best.
	 * @return an array indexed by seat id, so index 0 is unused
	 */
	public int[] bestRanks() {
		int[] ranks = new int[seatCount() + 1];
		Integer[] seats = IntStream.rangeClosed(1, seatCount()).boxed().toArray(Integer[]::new);
		Arrays.sort(seats, Comparator.<Integer>comparingInt(this::distanceFromFrontCentre)
			.thenComparingInt(this::row)
			.thenComparingInt(this::number));
		for (int rank = 1; rank <= seats.length; rank++) {
			ranks[seats[rank - 1]] = rank;
		}
		return ranks;
	}

	/** Twice the distance, so that it stays a whole number when a row has an even number of seats. */
	private int distanceFromFrontCentre(int seatId) {
		return 2 * row(seatId) + Math.abs(2 * number(seatId) - (this.seatsPerRow + 1));
	}

	private void check(int seatId) {
		if (!contains(seatId)) {
			throw new IllegalArgumentException("No seat " + seatId + " in a hall of " + seatCount() + " seats");
		}
	}

}
