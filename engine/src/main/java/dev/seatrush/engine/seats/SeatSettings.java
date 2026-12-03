package dev.seatrush.engine.seats;

import dev.seatrush.engine.show.ShowSettings;

/**
 * How long holds last and how often the sweeper runs, in show time.
 * @param holdMs how long a hold lasts, and how much each extension adds
 * @param maxExtensions how many times a hold can be extended
 * @param sweepEveryMs how often each show's sweeper frees holds that have run out
 */
public record SeatSettings(long holdMs, int maxExtensions, long sweepEveryMs) {

	/**
	 * The show's settings (ARCHITECTURE.md D19, 6.3), from {@code shared/show-settings.json} since
	 * M4: holds last 2:00 of show time, each extension adds 2:00, up to 10 times, and the sweeper runs
	 * every second of show time.
	 */
	public static final SeatSettings STANDARD = from(ShowSettings.standard());

	/** The hold length, the extensions and the sweep interval of these show settings. */
	public static SeatSettings from(ShowSettings settings) {
		return new SeatSettings(settings.timers().holdMs(), settings.timers().extensions(),
				settings.timers().sweepEveryMs());
	}

	public SeatSettings {
		if (holdMs <= 0 || maxExtensions < 0 || sweepEveryMs <= 0) {
			throw new IllegalArgumentException("Invalid seat settings: hold " + holdMs + " ms, " + maxExtensions
					+ " extensions, sweep every " + sweepEveryMs + " ms");
		}
	}

}
