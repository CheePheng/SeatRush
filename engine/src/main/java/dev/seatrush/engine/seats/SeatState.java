package dev.seatrush.engine.seats;

import java.util.Locale;

/** A seat's status, as stored in {@code seats.status}. */
public enum SeatState {

	FREE, HELD, SOLD;

	/** The name in API payloads: {@code free}, {@code held} or {@code sold}. */
	public String apiName() {
		return name().toLowerCase(Locale.ROOT);
	}

}
