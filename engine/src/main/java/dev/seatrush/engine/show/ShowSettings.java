package dev.seatrush.engine.show;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A show's settings (ARCHITECTURE.md D32): one file, {@code shared/show-settings.json}, read by the
 * engine and, from M10, bundled into the page, so the first screen's numbers stay true while the
 * server sleeps. The build copies the file into the engine's jar as the classpath resource
 * {@value #RESOURCE}.
 *
 * <p>It is read as a tree, field by field, and strictly: a missing field, a field of the wrong type,
 * a value out of range or a field nobody reads stops the engine at start-up, rather than leaving a
 * number on the page that the engine does not use. Times are milliseconds: of show time, except
 * those named {@code ...WallMs} and the payment and bank timings, which are wall-clock time.
 * @param settingsVersion sent with each show, so the page can tell which settings a show ran on
 * @param priceCoins the one price of a seat
 */
public record ShowSettings(int settingsVersion, HallSize hall, int priceCoins, Queue queue, Timers timers, Bots bots,
		Payments payments, Bank bank, Limits limits) {

	/** Where the build puts the file on the engine's classpath. */
	public static final String RESOURCE = "shared/show-settings.json";

	/**
	 * The hall: rows of equal length, row A at the front (Section 15: 18 rows of 24).
	 * @param rows at most 26 (A to Z)
	 */
	public record HallSize(int rows, int seatsPerRow) {

		public int seats() {
			return this.rows * this.seatsPerRow;
		}

	}

	/**
	 * The queue and the gate (6.2).
	 * @param doorsOpenAtMs when the waiting room is shuffled into the queue
	 * @param gateRatePerSec at most this many admissions a second of show time
	 * @param choosingCap at most this many buyers choosing at once
	 * @param estimateWindowMs the estimate's rate is admissions over this much show time
	 * @param estimateMinHistoryMs until this much show time has passed since the doors opened, the
	 * estimate uses the gate's set rate
	 * @param fastForwardSpeed how much faster show time runs while the visitor skips the wait
	 */
	public record Queue(long doorsOpenAtMs, int gateRatePerSec, int choosingCap, long estimateWindowMs,
			long estimateMinHistoryMs, int fastForwardSpeed) {
	}

	/**
	 * Turns and holds (D19).
	 * @param turnMs how long an admitted buyer has to pick a seat
	 * @param holdMs how long a hold lasts, and what each extension adds
	 * @param extensions how many times a turn, and a hold, can be extended
	 * @param warningMs how long before the end the page warns (the page's)
	 * @param awayLimitMs the pause a visitor's hidden page gets, in all, per show (M5)
	 * @param sweepEveryMs how often each show's sweeper frees holds that have run out
	 */
	public record Timers(long turnMs, long holdMs, int extensions, long warningMs, long awayLimitMs, long sweepEveryMs) {
	}

	/**
	 * The bots (Section 8).
	 * @param count bots in a show
	 * @param waitingAtDoors how many of them are in the waiting room when the doors open; the rest
	 * arrive after that
	 * @param arrivalsOverMs the rest arrive over this much show time after the doors open
	 * @param thinkMinMs the shortest time a bot thinks, once admitted, before it picks a seat
	 * @param thinkMaxMs the longest
	 * @param maxAttempts a bot tries at most this many seats, then leaves
	 * @param stagedPaymentsPer100 how many bot payments in 100 are staged to time out
	 * @param retryMinMs the shortest wait before a bot retries a payment that timed out
	 * @param retryMaxMs the longest
	 * @param snapshotEveryMs the conductor reads the bots' snapshot of free seats again at its first look
	 * this long (show time) or more after its last read, so the snapshot can be a look's gap older
	 * @param stopAfterWallMs the bots stop this long after the doors open (wall time, D21), if the
	 * show has not sold out
	 */
	public record Bots(int count, int waitingAtDoors, long arrivalsOverMs, long thinkMinMs, long thinkMaxMs,
			int maxAttempts, int stagedPaymentsPer100, long retryMinMs, long retryMaxMs, long snapshotEveryMs,
			long stopAfterWallMs) {
	}

	/** The engine's payment timings (6.4, D13), wall-clock time. */
	public record Payments(long connectTimeoutMs, long readTimeoutMs, long recheckAfterMs, long leaseForMs,
			long voidAfterMs, long reconcileEveryMs, int leaseBatch, long claimForMs) {
	}

	/** Pretend Bank's timings (6.4), wall-clock time. */
	public record Bank(long lateAnswerMs, long firstCallbackMs, long firstCallbackAfterLateMs,
			long secondCallbackMinMs, long secondCallbackMaxMs, long redeliverAfterMs, long deliverEveryMs) {
	}

	/**
	 * The engine's limits (D15, D21); the HTTP layer applies them from M5.
	 * @param showsAtOnce shows running at once
	 * @param quietAfterWallMs a show ends this long after the visitor's last poll
	 * @param showCeilingWallMs every show ends this long after it was created
	 */
	public record Limits(int showsAtOnce, long quietAfterWallMs, long showCeilingWallMs) {
	}

	private static final class Standard {

		static final ShowSettings SETTINGS = load();

	}

	public ShowSettings {
		require(settingsVersion >= 1, "settingsVersion is at least 1");
		require(hall.rows() >= 1 && hall.rows() <= 26 && hall.seatsPerRow() >= 1, "the hall has 1 to 26 rows of seats");
		require(priceCoins > 0, "the price is positive");
		require(queue.doorsOpenAtMs() >= 0 && queue.gateRatePerSec() > 0 && queue.choosingCap() > 0,
				"the doors, the gate's rate and the choosing cap");
		require(queue.estimateWindowMs() > 0 && queue.estimateMinHistoryMs() > 0
				&& queue.estimateMinHistoryMs() <= queue.estimateWindowMs(), "the estimate's window and history");
		require(queue.fastForwardSpeed() == ShowClock.FAST_FORWARD_SPEED,
				"the fast-forward speed is " + ShowClock.FAST_FORWARD_SPEED + ", as the shows table allows");
		require(timers.turnMs() > 0 && timers.holdMs() > 0 && timers.extensions() >= 0 && timers.warningMs() > 0
				&& timers.awayLimitMs() >= 0 && timers.sweepEveryMs() > 0, "the turn, hold and sweep timers");
		require(bots.count() >= 0 && bots.waitingAtDoors() >= 0 && bots.waitingAtDoors() <= bots.count(),
				"the bots, and those waiting at the doors");
		require(bots.arrivalsOverMs() > 0 && bots.thinkMinMs() >= 0 && bots.thinkMaxMs() >= bots.thinkMinMs(),
				"the bots' arrivals and think times");
		require(bots.maxAttempts() >= 1 && bots.stagedPaymentsPer100() >= 0 && bots.stagedPaymentsPer100() <= 100,
				"the bots' attempts and staged payments");
		require(bots.retryMinMs() >= 0 && bots.retryMaxMs() >= bots.retryMinMs() && bots.snapshotEveryMs() > 0
				&& bots.stopAfterWallMs() > 0, "the bots' retries, snapshot and stop");
		require(payments.connectTimeoutMs() > 0 && payments.readTimeoutMs() > 0 && payments.recheckAfterMs() > 0
				&& payments.leaseForMs() > 0 && payments.voidAfterMs() > 0 && payments.reconcileEveryMs() > 0
				&& payments.leaseBatch() > 0 && payments.claimForMs() > 0, "the payment timings");
		require(bank.lateAnswerMs() > payments.readTimeoutMs(),
				"the bank's late answer comes after the engine's read timeout, so the staged call times out");
		require(bank.firstCallbackMs() >= 0 && bank.firstCallbackAfterLateMs() >= 0 && bank.secondCallbackMinMs() >= 0
				&& bank.secondCallbackMaxMs() >= bank.secondCallbackMinMs() && bank.redeliverAfterMs() > 0
				&& bank.deliverEveryMs() > 0, "the bank's callback timings");
		require(limits.showsAtOnce() >= 1 && limits.quietAfterWallMs() > 0 && limits.showCeilingWallMs() > 0,
				"the limits");
	}

	/** The settings the engine ships with, read once from {@value #RESOURCE}. */
	public static ShowSettings standard() {
		return Standard.SETTINGS;
	}

	/** Reads {@value #RESOURCE} from the classpath. */
	public static ShowSettings load() {
		try (InputStream in = ShowSettings.class.getClassLoader().getResourceAsStream(RESOURCE)) {
			if (in == null) {
				throw new IllegalStateException("No " + RESOURCE + " on the classpath: the build copies it from "
						+ "shared/show-settings.json");
			}
			return parse(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Could not read " + RESOURCE, ex);
		}
	}

	/**
	 * Reads settings from the file's text.
	 * @throws IllegalArgumentException if a field is missing, unknown, of the wrong type or out of
	 * range
	 */
	public static ShowSettings parse(String json) {
		Fields root = new Fields("", JsonMapper.builder().build().readTree(json));
		Fields hall = root.object("hall");
		Fields queue = root.object("queue");
		Fields timers = root.object("timers");
		Fields bots = root.object("bots");
		Fields payments = root.object("payments");
		Fields bank = root.object("bank");
		Fields limits = root.object("limits");
		ShowSettings settings = new ShowSettings(root.integer("settingsVersion"),
				new HallSize(hall.integer("rows"), hall.integer("seatsPerRow")), root.integer("priceCoins"),
				new Queue(queue.number("doorsOpenAtMs"), queue.integer("gateRatePerSec"), queue.integer("choosingCap"),
						queue.number("estimateWindowMs"), queue.number("estimateMinHistoryMs"),
						queue.integer("fastForwardSpeed")),
				new Timers(timers.number("turnMs"), timers.number("holdMs"), timers.integer("extensions"),
						timers.number("warningMs"), timers.number("awayLimitMs"), timers.number("sweepEveryMs")),
				new Bots(bots.integer("count"), bots.integer("waitingAtDoors"), bots.number("arrivalsOverMs"),
						bots.number("thinkMinMs"), bots.number("thinkMaxMs"), bots.integer("maxAttempts"),
						bots.integer("stagedPaymentsPer100"), bots.number("retryMinMs"), bots.number("retryMaxMs"),
						bots.number("snapshotEveryMs"), bots.number("stopAfterWallMs")),
				new Payments(payments.number("connectTimeoutMs"), payments.number("readTimeoutMs"),
						payments.number("recheckAfterMs"), payments.number("leaseForMs"), payments.number("voidAfterMs"),
						payments.number("reconcileEveryMs"), payments.integer("leaseBatch"),
						payments.number("claimForMs")),
				new Bank(bank.number("lateAnswerMs"), bank.number("firstCallbackMs"),
						bank.number("firstCallbackAfterLateMs"), bank.number("secondCallbackMinMs"),
						bank.number("secondCallbackMaxMs"), bank.number("redeliverAfterMs"), bank.number("deliverEveryMs")),
				new Limits(limits.integer("showsAtOnce"), limits.number("quietAfterWallMs"),
						limits.number("showCeilingWallMs")));
		List<String> unread = new ArrayList<>();
		for (Fields fields : List.of(root, hall, queue, timers, bots, payments, bank, limits)) {
			unread.addAll(fields.unread());
		}
		if (!unread.isEmpty()) {
			throw new IllegalArgumentException("Show settings that nothing reads: " + unread);
		}
		return settings;
	}

	private static void require(boolean condition, String what) {
		if (!condition) {
			throw new IllegalArgumentException("Invalid show settings: " + what);
		}
	}

	/** One object of the file, read field by field, remembering which fields were read. */
	private static final class Fields {

		private final String path;

		private final JsonNode node;

		private final Set<String> read = new LinkedHashSet<>();

		Fields(String path, JsonNode node) {
			if (!node.isObject()) {
				throw new IllegalArgumentException("Show settings: " + (path.isEmpty() ? "the file" : path)
						+ " is not an object");
			}
			this.path = path;
			this.node = node;
		}

		Fields object(String name) {
			return new Fields(name(name), field(name));
		}

		long number(String name) {
			JsonNode value = field(name);
			if (!value.isIntegralNumber() || !value.canConvertToLong()) {
				throw new IllegalArgumentException("Show settings: " + name(name) + " is not a whole number: " + value);
			}
			return value.longValue();
		}

		int integer(String name) {
			return Math.toIntExact(number(name));
		}

		List<String> unread() {
			return this.node.propertyNames().stream().filter((name) -> !this.read.contains(name)).map(this::name).toList();
		}

		private JsonNode field(String name) {
			JsonNode value = this.node.get(name);
			if (value == null) {
				throw new IllegalArgumentException("Show settings: " + name(name) + " is missing");
			}
			this.read.add(name);
			return value;
		}

		private String name(String field) {
			return this.path.isEmpty() ? field : this.path + "." + field;
		}

	}

}
