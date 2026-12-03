package dev.seatrush.engine.queue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.IntSupplier;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;

/**
 * One show's fair queue and its gate (ARCHITECTURE.md 6.2, D17), in memory, as D7 places it.
 *
 * <p>Buyers who arrive before the doors open wait in the waiting room. When the doors open, the
 * waiting room is shuffled (Fisher-Yates, with the show's seeded {@link SplittableRandom}) and each
 * buyer gets a place, 1 for the first; after that, each arrival gets the next place, at the back:
 * first come, first served. One place per buyer, and nobody re-enters.
 *
 * <p>The gate admits the buyer at the head of the queue, and only that buyer, when a token is
 * available ({@code gateRatePerSec} a second of show time, at most one at a time), fewer than
 * {@code choosingCap} buyers are choosing, and the free seats outnumber the buyers choosing. Each
 * admission gets the next sequence number, written to {@code buyers.admission_seq}, so the
 * end-of-show check can recompute, in SQL, whether anyone was admitted out of order.
 *
 * <p>The tokens are a due time, kept exactly: in units of 1/{@code gateRatePerSec} ms, a token comes
 * due every 1,000 units. An admission within a millisecond of its token's due time moves the next one
 * on from that due time, so admissions at whole milliseconds keep the rate (84, 83 and 83 ms apart at
 * 12 a second); a later one, after the gate waited for seats or for the choosing cap, moves it on from
 * the admission itself. So no second of show time holds more than {@code gateRatePerSec} admissions.
 * (Changed after M4's second review: a bucket that held one token plus a millisecond's worth, full
 * after any wait, let 13 in within 999 ms.)
 *
 * <p>The queue runs on show time only: a fast-forward changes how fast show time passes, not the
 * order, the places or the show times of the admissions. Not thread-safe: the show's conductor owns
 * it, under the show's lock.
 * @param <B> a buyer
 */
public final class ShowQueue<B> {

	/**
	 * A buyer and their place.
	 * @param place 1 for the first in the queue
	 */
	public record Placed<B>(B buyer, int place) {
	}

	/**
	 * An admission.
	 * @param sequence the admission's number, 1 for the first: {@code buyers.admission_seq}
	 * @param atMs the show time of the admission
	 */
	public record Admission<B>(B buyer, int place, int sequence, long atMs) {
	}

	/** What a token costs, in units of 1/{@code gateRatePerSec} ms: a token is due every 1,000 units. */
	private static final long TOKEN = 1_000;

	private final long doorsOpenAtMs;

	private final int gateRatePerSec;

	private final int choosingCap;

	private final List<B> waitingRoom = new ArrayList<>();

	/** The queue, head first, by place. */
	private final LinkedHashMap<B, Integer> queue = new LinkedHashMap<>();

	/** Everyone who ever had a place: nobody gets a second one. */
	private final Set<B> placedEver = new HashSet<>();

	private final WaitEstimator estimator;

	private boolean doorsOpen;

	private int lastPlace;

	private int lastAdmission;

	/** When the gate's next token is due, in units of 1/{@code gateRatePerSec} ms (show time). */
	private long tokenDue;

	public ShowQueue(long doorsOpenAtMs, int gateRatePerSec, int choosingCap, long estimateWindowMs,
			long estimateMinHistoryMs) {
		if (gateRatePerSec <= 0 || choosingCap <= 0) {
			throw new IllegalArgumentException("Invalid gate: rate " + gateRatePerSec + ", cap " + choosingCap);
		}
		this.doorsOpenAtMs = doorsOpenAtMs;
		this.gateRatePerSec = gateRatePerSec;
		this.choosingCap = choosingCap;
		this.estimator = new WaitEstimator(doorsOpenAtMs, gateRatePerSec, estimateWindowMs, estimateMinHistoryMs);
	}

	/** Shuffles a list in place: Fisher-Yates, each order equally likely for a uniform random source. */
	public static <T> void shuffle(List<T> list, SplittableRandom random) {
		for (int i = list.size() - 1; i > 0; i--) {
			int j = random.nextInt(i + 1);
			T swapped = list.get(i);
			list.set(i, list.get(j));
			list.set(j, swapped);
		}
	}

	public long doorsOpenAtMs() {
		return this.doorsOpenAtMs;
	}

	public boolean doorsOpen() {
		return this.doorsOpen;
	}

	/** A buyer arrives before the doors open, in the waiting room. */
	public void enterWaitingRoom(B buyer) {
		if (this.doorsOpen) {
			throw new IllegalStateException("The doors are open: arrivals join the queue");
		}
		if (this.waitingRoom.contains(buyer)) {
			throw new IllegalArgumentException("One place per buyer: " + buyer + " is already waiting");
		}
		this.waitingRoom.add(buyer);
	}

	/** How many wait in the waiting room. */
	public int inWaitingRoom() {
		return this.waitingRoom.size();
	}

	/**
	 * Opens the doors: shuffles the waiting room into the queue, places 1 to n.
	 * @return the buyers in place order
	 */
	public List<Placed<B>> openDoors(SplittableRandom random) {
		if (this.doorsOpen) {
			throw new IllegalStateException("The doors are already open");
		}
		this.doorsOpen = true;
		// The first token is due as the doors open.
		this.tokenDue = units(this.doorsOpenAtMs);
		List<B> shuffled = new ArrayList<>(this.waitingRoom);
		this.waitingRoom.clear();
		shuffle(shuffled, random);
		List<Placed<B>> placed = new ArrayList<>(shuffled.size());
		for (B buyer : shuffled) {
			placed.add(join(buyer));
		}
		return placed;
	}

	/** A buyer arrives after the doors opened, and joins the back of the queue. */
	public Placed<B> arrive(B buyer) {
		if (!this.doorsOpen) {
			throw new IllegalStateException("The doors are not open: arrivals wait in the waiting room");
		}
		return join(buyer);
	}

	/** Buyers in the queue, not yet admitted. */
	public int waiting() {
		return this.queue.size();
	}

	/** How many buyers in the queue are ahead of this one; -1 if it is not in the queue. */
	public int ahead(B buyer) {
		Integer place = this.queue.get(buyer);
		if (place == null) {
			return -1;
		}
		int ahead = 0;
		for (int other : this.queue.values()) {
			if (other < place) {
				ahead++;
			}
			else {
				break;
			}
		}
		return ahead;
	}

	/** The buyers still in the queue, head first. */
	public List<B> queued() {
		return List.copyOf(this.queue.keySet());
	}

	/**
	 * Takes buyers out of the queue without admitting them (bots that stopped, a show that ended).
	 * @return how many left
	 */
	public int leave(Predicate<B> which) {
		int left = 0;
		for (Iterator<B> it = this.queue.keySet().iterator(); it.hasNext();) {
			if (which.test(it.next())) {
				it.remove();
				left++;
			}
		}
		return left;
	}

	/**
	 * Admits the head of the queue, if the gate lets them in now.
	 * @param choosing buyers choosing now
	 * @param freeSeats the seats free now (free, or held with the hold run out); asked only if the
	 * other rules let someone in
	 * @return the admission, or null if nobody may go in now
	 */
	public @Nullable Admission<B> admit(long nowMs, int choosing, IntSupplier freeSeats) {
		if (!this.doorsOpen || this.queue.isEmpty()) {
			return null;
		}
		long now = units(nowMs);
		if (now < this.tokenDue || choosing >= this.choosingCap) {
			return null;
		}
		if (freeSeats.getAsInt() <= choosing) {
			return null;
		}
		Iterator<Map.Entry<B, Integer>> head = this.queue.entrySet().iterator();
		Map.Entry<B, Integer> first = head.next();
		head.remove();
		// Under a millisecond late: the rounding of a look at whole milliseconds, carried. Later: the
		// gate waited, and the next token is a whole token after this admission.
		this.tokenDue = ((now - this.tokenDue < this.gateRatePerSec) ? this.tokenDue : now) + TOKEN;
		this.lastAdmission++;
		this.estimator.admitted(nowMs);
		return new Admission<>(first.getKey(), first.getValue(), this.lastAdmission, nowMs);
	}

	/**
	 * When the gate's next token is due, if it has none now: the show time the conductor should look
	 * again by.
	 */
	public long nextTokenAtMs(long nowMs) {
		if (units(nowMs) >= this.tokenDue) {
			return nowMs;
		}
		return Math.ceilDiv(this.tokenDue, this.gateRatePerSec);
	}

	/** The estimate for a buyer with {@code ahead} buyers ahead of them, now. */
	public WaitEstimate estimate(long nowMs, int ahead) {
		return this.estimator.estimate(nowMs, ahead);
	}

	/** The rate the queue moves at now ({@code gateRatePerSec} in the state). */
	public WaitEstimate rate(long nowMs) {
		return this.estimator.rate(nowMs);
	}

	/** Admissions so far. */
	public int admitted() {
		return this.lastAdmission;
	}

	private Placed<B> join(B buyer) {
		if (!this.placedEver.add(buyer)) {
			throw new IllegalArgumentException("One place per buyer, and nobody re-enters: " + buyer + " had one");
		}
		this.lastPlace++;
		this.queue.put(buyer, this.lastPlace);
		return new Placed<>(buyer, this.lastPlace);
	}

	/** A show time in units of 1/{@code gateRatePerSec} ms, the tokens' units. */
	private long units(long showMs) {
		return showMs * this.gateRatePerSec;
	}

}
