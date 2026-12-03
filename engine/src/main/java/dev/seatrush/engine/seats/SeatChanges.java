package dev.seatrush.engine.seats;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One show's stream of seat changes, for {@code GET /state?since=} (ARCHITECTURE.md Section 5,
 * {@code seats.changes}). Each change has a cursor, 1 for the first, so a reader asks for the
 * changes after the last cursor it saw.
 *
 * <p>{@link SeatService} adds a change just before the transaction that made it commits, while
 * that transaction still holds the seat's row lock. Another change to the same seat has to wait
 * for that lock, so for each seat the stream's order is the order the database committed the
 * changes in. If a commit fails after its change was added (the connection or the database failed),
 * the stream holds a change that did not happen.
 */
public final class SeatChanges {

	/**
	 * A seat change.
	 * @param cursor its position in the stream, from 1
	 * @param showTimeMs the show time of the statement that made it
	 */
	public record Change(long cursor, long showTimeMs, int seatId, SeatState state) {
	}

	private final ReentrantLock lock = new ReentrantLock();

	private final List<Change> changes = new ArrayList<>();

	void add(long showTimeMs, int seatId, SeatState state) {
		this.lock.lock();
		try {
			this.changes.add(new Change(this.changes.size() + 1, showTimeMs, seatId, state));
		}
		finally {
			this.lock.unlock();
		}
	}

	/** The changes after {@code cursor}, oldest first; {@code since(0)} returns them all. */
	public List<Change> since(long cursor) {
		this.lock.lock();
		try {
			int from = (int) Math.clamp(cursor, 0, this.changes.size());
			return List.copyOf(this.changes.subList(from, this.changes.size()));
		}
		finally {
			this.lock.unlock();
		}
	}

	/** The cursor of the newest change, 0 if there is none. */
	public long cursor() {
		this.lock.lock();
		try {
			return this.changes.size();
		}
		finally {
			this.lock.unlock();
		}
	}

}
