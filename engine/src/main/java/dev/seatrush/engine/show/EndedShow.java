package dev.seatrush.engine.show;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import dev.seatrush.engine.seats.Hall;
import org.jspecify.annotations.Nullable;

/**
 * What the engine keeps of a show once it has ended (M5): enough to answer {@code GET /state} with
 * the result, and the show's actions with {@code 410 show_ended}, until the container sleeps (D6). A
 * running show keeps its bots, queue and buyers in memory; this keeps a few hundred bytes for each of
 * its HTTP buyers instead.
 * @param result the end-of-show result; null if the check failed (the API then answers
 * {@code 410 show_ended})
 * @param views each HTTP buyer's last view of the show (the visitor's, or a crowd's buyers')
 * @param stagedPayments for each HTTP buyer, the payments whose {@code 202} said {@code staged: true}
 * @param cursor the show's stream's last cursor
 */
public record EndedShow(UUID showId, long seed, int settingsVersion, Hall hall, boolean crowd, String endReason,
		@Nullable ShowResult result, Map<UUID, BuyerView> views, Map<UUID, Set<UUID>> stagedPayments,
		LiveShow.Counters counters, long cursor) {

	/** Whether the buyer acted through the API in this show. */
	public boolean hasHttpBuyer(UUID buyerId) {
		return this.views.containsKey(buyerId);
	}

	/** Whether this buyer's {@code 202} for the payment said {@code staged: true}. */
	public boolean paymentStaged(UUID buyerId, UUID paymentId) {
		Set<UUID> staged = this.stagedPayments.get(buyerId);
		return staged != null && staged.contains(paymentId);
	}

}
