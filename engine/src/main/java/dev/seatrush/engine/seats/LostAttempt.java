package dev.seatrush.engine.seats;

import java.util.UUID;

import org.jspecify.annotations.Nullable;

/**
 * How a hold attempt on a seat lost (ARCHITECTURE.md 6.3).
 *
 * <p>Before its conditional update, the attempt reads the seat. It was a {@code race} if that read
 * found the seat free (or held, with the hold run out), since another hold or sale then committed
 * between the read and the update; or if the read found a hold whose commit came after the attempt
 * started. Otherwise the seat was already someone else's when the attempt started: a try at a taken
 * seat. The time of a hold's commit is taken just before the commit, never after, so every attempt
 * counted as a race is one, and {@code races} is a lower bound.
 * @param race whether the seat was taken after the attempt started
 * @param seen the seat's status when the attempt read it
 * @param seenHolder who held or bought the seat when the attempt read it, if anyone
 */
public record LostAttempt(boolean race, SeatState seen, @Nullable UUID seenHolder) {
}
