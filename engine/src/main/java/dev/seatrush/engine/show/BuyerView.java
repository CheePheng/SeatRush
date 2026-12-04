package dev.seatrush.engine.show;

import java.util.UUID;

import org.jspecify.annotations.Nullable;

/**
 * A buyer's show as the engine sees it at one moment: what {@code GET /state} builds its {@code you},
 * {@code queue} and {@code seats} parts from (ARCHITECTURE.md Section 5). Show times are in ms of show
 * time.
 * @param phase {@code arriving} (a crowd buyer not placed yet), {@code doors}, {@code queue},
 * {@code turn}, {@code held}, {@code paying} or {@code done}; the API says {@code ended} once the show
 * is {@code over}
 * @param place the buyer's place in the queue, 0 before the doors open
 * @param ahead buyers ahead in the queue, while in it; -1 otherwise
 * @param behind buyers behind in the queue, while in it; -1 otherwise
 * @param estimateMs the estimate now, while in the queue; null when there is none
 * @param estimateBasis {@code measured}, {@code gate_rate} or {@code none}, while in the queue
 * @param firstEstimateMs the first estimate, given when the doors opened or on arrival
 * @param turnEndsAtMs while choosing: when the turn ends (while paused, as if it went on from now)
 * @param gateRatePerSec the measured rate (or the gate's set rate, before 2 s of history)
 * @param likelySoldOutBeforeYou whether the buyers ahead are at least the seats still free or held
 * @param botAttemptsOnYourSeat bots' failed attempts at the visitor's held seat (6.3)
 * @param paused whether the visitor's page is hidden and their turn and hold paused (M5)
 * @param holdExtensionsLeft the hold's extensions left, while holding (M5)
 * @param lastPaymentId the payment the buyer's last pay answer named, if any (M5)
 * @param lastPaymentStaged whether that payment's {@code 202} said {@code staged: true} (M5)
 * @param over whether the show is ending or has ended (M5)
 */
public record BuyerView(UUID showId, UUID buyerId, String phase, long showTimeMs, int speed, int place, int ahead,
		int behind, @Nullable Long estimateMs, @Nullable String estimateBasis, @Nullable Long firstEstimateMs,
		@Nullable String firstEstimateBasis, @Nullable Long turnEndsAtMs, int turnExtensionsLeft,
		@Nullable UUID holdId, int seatId, @Nullable Long heldUntilMs, @Nullable UUID paymentId,
		@Nullable String outcome, int waiting, int choosing, double gateRatePerSec, int seatsFree, int seatsHeld,
		int seatsSold, boolean likelySoldOutBeforeYou, long botAttemptsOnYourSeat, boolean paused,
		int holdExtensionsLeft, @Nullable UUID lastPaymentId, boolean lastPaymentStaged, boolean over) {
}
