package dev.seatrush.engine.seats;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.ToLongFunction;

/**
 * One show's stream for {@code GET /state?since=} (ARCHITECTURE.md Section 5): its seat changes
 * ({@code seats.changes}) and, since M5, its admissions ({@code queue.admitted}). Every entry has a
 * cursor, 1 for the first, from one counter for both kinds, so a reader asks for what came after the
 * last cursor it saw and gets both kinds; a stream of seat changes alone has cursors 1, 2, 3 and so
 * on.
 *
 * <p>{@link SeatService} adds a change just before the transaction that made it commits, while
 * that transaction still holds the seat's row lock. Another change to the same seat has to wait
 * for that lock, so for each seat the stream's order is the order the database committed the
 * changes in. If a commit fails after its change was added (the connection or the database failed),
 * the stream holds a change that did not happen. The show adds each admission as the gate makes it,
 * with the buyer's turn, under the show's lock, so a state that shows the turn shows the admission.
 */
public final class SeatChanges {

	/**
	 * A seat change.
	 * @param cursor its position in the stream, from 1
	 * @param showTimeMs the show time of the statement that made it
	 */
	public record Change(long cursor, long showTimeMs, int seatId, SeatState state) {
	}

	/**
	 * An admission through the gate (added in M5).
	 * @param cursor its position in the stream
	 * @param showTimeMs the show time of the admission
	 */
	public record Admitted(long cursor, long showTimeMs) {
	}

	private final ReentrantLock lock = new ReentrantLock();

	private final List<Change> changes = new ArrayList<>();

	private final List<Admitted> admissions = new ArrayList<>();

	/** The newest cursor given out, 0 before the first entry. Guarded by lock. */
	private long last;

	void add(long showTimeMs, int seatId, SeatState state) {
		this.lock.lock();
		try {
			this.changes.add(new Change(++this.last, showTimeMs, seatId, state));
		}
		finally {
			this.lock.unlock();
		}
	}

	/** Adds an admission, at its show time. */
	public void admitted(long showTimeMs) {
		this.lock.lock();
		try {
			this.admissions.add(new Admitted(++this.last, showTimeMs));
		}
		finally {
			this.lock.unlock();
		}
	}

	/** The seat changes after {@code cursor}, oldest first; {@code since(0)} returns them all. */
	public List<Change> since(long cursor) {
		this.lock.lock();
		try {
			return after(this.changes, cursor, Change::cursor);
		}
		finally {
			this.lock.unlock();
		}
	}

	/** The admissions after {@code cursor}, oldest first. */
	public List<Admitted> admittedSince(long cursor) {
		this.lock.lock();
		try {
			return after(this.admissions, cursor, Admitted::cursor);
		}
		finally {
			this.lock.unlock();
		}
	}

	/**
	 * What a reader that has seen the entries up to {@code since} has not: the newest cursor, and the
	 * seat changes and admissions after {@code since} up to it, read together, so that the next read
	 * from that cursor misses nothing and repeats nothing.
	 */
	public record Window(long cursor, List<Change> changes, List<Admitted> admissions) {
	}

	/** {@link Window} after {@code since}. */
	public Window window(long since) {
		this.lock.lock();
		try {
			return new Window(this.last, after(this.changes, since, Change::cursor),
					after(this.admissions, since, Admitted::cursor));
		}
		finally {
			this.lock.unlock();
		}
	}

	/** The cursor of the newest entry, 0 if there is none. */
	public long cursor() {
		this.lock.lock();
		try {
			return this.last;
		}
		finally {
			this.lock.unlock();
		}
	}

	/** The entries of a list kept in cursor order whose cursor is after {@code cursor}. */
	private static <T> List<T> after(List<T> entries, long cursor, ToLongFunction<T> cursorOf) {
		int low = 0;
		int high = entries.size();
		while (low < high) {
			int middle = (low + high) >>> 1;
			if (cursorOf.applyAsLong(entries.get(middle)) <= cursor) {
				low = middle + 1;
			}
			else {
				high = middle;
			}
		}
		return List.copyOf(entries.subList(low, entries.size()));
	}

}
