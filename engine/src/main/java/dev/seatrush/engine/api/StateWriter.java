package dev.seatrush.engine.api;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import dev.seatrush.engine.payments.Payment;
import dev.seatrush.engine.payments.PaymentService;
import dev.seatrush.engine.payments.PaymentStatus;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.SeatChanges;
import dev.seatrush.engine.show.BuyerView;
import dev.seatrush.engine.show.EndedShow;
import dev.seatrush.engine.show.LiveShow;
import dev.seatrush.engine.show.ShowResult;
import org.jspecify.annotations.Nullable;

import org.springframework.stereotype.Component;

/**
 * {@code GET /state} (ARCHITECTURE.md Section 5): one buyer's view of their show, the seat changes and
 * admissions after the cursor they last saw, and the result once the end-of-show check has run.
 * Arrays are {@code [showTimeMs, ...]} to keep polls small.
 *
 * <p>The cursor counts one stream per show (seat changes and admissions, {@link SeatChanges}); the
 * changes and admissions after {@code since} come with the newest cursor, read together, so the next
 * poll from that cursor misses nothing and repeats nothing. An ended show sends no more changes: its
 * page has the result.
 */
@Component
class StateWriter {

	/** Polls while playing (D14): once a second. */
	static final int POLL_MS = 1_000;

	/** A crowd's buyers poll every 5 s while they wait (Section 12, the load test). */
	static final int CROWD_WAITING_POLL_MS = 5_000;

	private final PaymentService payments;

	private final ApiReads reads;

	private final Clock clock;

	StateWriter(PaymentService payments, ApiReads reads, Clock clock) {
		this.payments = payments;
		this.reads = reads;
		this.clock = clock;
	}

	/** The state of a running show for one of its HTTP buyers. */
	Map<String, Object> live(LiveShow show, UUID buyerId, long since) {
		// The view first: the stream read after it has everything the view shows (an admission goes into
		// the stream with the turn it gives), and perhaps a little more, which the page applies anyway.
		BuyerView view = show.view(buyerId);
		SeatChanges.Window window = show.seats().changes().window(since);
		Integer suggested = null;
		if (!view.over() && view.phase().equals("turn")) {
			int best = show.suggestedSeat();
			suggested = (best > 0) ? best : null;
		}
		ShowResult result = show.result().isDone() && !show.result().isCompletedExceptionally()
				? show.result().getNow(null) : null;
		return state(view, show.seats().hall(), show.crowd(), window.cursor(), changes(window.changes()),
				admitted(window.admissions()), show.counters(), suggested, (result != null) ? result.fields() : null);
	}

	/** The state of an ended show, with its result, for one of its HTTP buyers. */
	Map<String, Object> ended(EndedShow show, UUID buyerId, long since) {
		BuyerView view = show.views().get(buyerId);
		ShowResult result = show.result();
		return state(view, show.hall(), show.crowd(), since, List.of(), List.of(), show.counters(), null,
				(result != null) ? result.fields() : null);
	}

	private Map<String, Object> state(BuyerView view, Hall hall, boolean crowd, long cursor, List<Object> changes,
			List<Object> admitted, LiveShow.Counters counters, @Nullable Integer suggestedSeatId,
			@Nullable Map<String, Object> result) {
		String phase = view.over() ? "ended" : view.phase();
		Map<String, Object> state = new LinkedHashMap<>();
		state.put("cursor", cursor);
		state.put("serverTimeMs", this.clock.millis());
		state.put("showTimeMs", view.showTimeMs());
		state.put("speed", view.speed());
		state.put("phase", phase);
		boolean waiting = phase.equals("arriving") || phase.equals("doors") || phase.equals("queue");
		state.put("nextPollMs", (crowd && waiting) ? CROWD_WAITING_POLL_MS : POLL_MS);

		Map<String, Object> you = new LinkedHashMap<>();
		you.put("place", (view.place() > 0) ? view.place() : null);
		you.put("ahead", (view.ahead() >= 0) ? view.ahead() : null);
		you.put("estimateMs", view.estimateMs());
		you.put("estimateBasis", view.estimateBasis());
		you.put("firstEstimateMs", view.firstEstimateMs());
		you.put("turnEndsAtMs", view.turnEndsAtMs());
		you.put("turnExtensionsLeft", view.turnExtensionsLeft());
		you.put("paused", view.paused());
		you.put("hold", hold(view));
		you.put("payment", payment(view));
		you.put("ticket", ticket(view, hall));
		you.put("botAttemptsOnYourSeat", view.botAttemptsOnYourSeat());
		you.put("likelySoldOutBeforeYou", view.likelySoldOutBeforeYou());
		you.put("suggestedSeatId", suggestedSeatId);
		you.put("outcome", view.outcome());
		state.put("you", you);

		Map<String, Object> queue = new LinkedHashMap<>();
		queue.put("waiting", view.waiting());
		queue.put("behind", (view.behind() >= 0) ? view.behind() : null);
		queue.put("choosing", view.choosing());
		queue.put("gateRatePerSec", view.gateRatePerSec());
		queue.put("admitted", admitted);
		state.put("queue", queue);

		Map<String, Object> seats = new LinkedHashMap<>();
		seats.put("free", view.seatsFree());
		seats.put("held", view.seatsHeld());
		seats.put("sold", view.seatsSold());
		seats.put("changes", changes);
		state.put("seats", seats);

		Map<String, Object> counted = new LinkedHashMap<>();
		counted.put("triedTakenSeats", counters.triedTakenSeats());
		counted.put("races", counters.races());
		counted.put("botAttemptsOnHeldSeats", counters.botAttemptsOnHeldSeats());
		counted.put("paymentsRetried", counters.paymentsRetried());
		counted.put("secondTicketsRefused", counters.secondTicketsRefused());
		state.put("counters", counted);
		state.put("result", result);
		return state;
	}

	private static @Nullable Map<String, Object> hold(BuyerView view) {
		if (view.holdId() == null || !(view.phase().equals("held") || view.phase().equals("paying"))) {
			return null;
		}
		Map<String, Object> hold = new LinkedHashMap<>();
		hold.put("holdId", view.holdId().toString());
		hold.put("seatId", view.seatId());
		hold.put("heldUntilMs", view.heldUntilMs());
		hold.put("extensionsLeft", view.holdExtensionsLeft());
		return hold;
	}

	private @Nullable Map<String, Object> payment(BuyerView view) {
		UUID paymentId = view.lastPaymentId();
		if (paymentId == null) {
			return null;
		}
		Optional<Payment> payment = this.payments.find(paymentId);
		return payment.map((found) -> payment(found, view.lastPaymentStaged())).orElse(null);
	}

	/**
	 * A payment, as {@code you.payment} and {@code GET /payments/{id}} show it.
	 * @param staged whether the buyer's {@code 202} for it said {@code staged: true}: the column
	 * {@code payments.staged} records only that the first call carried the header (M3's review)
	 */
	static Map<String, Object> payment(Payment payment, boolean staged) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("paymentId", payment.id().toString());
		body.put("status", payment.status().apiName());
		body.put("staged", staged);
		body.put("settledBy", (payment.settledBy() != null) ? payment.settledBy().apiName() : null);
		body.put("retryFoundCharge", payment.retryFoundCharge());
		body.put("recoveredFromTimeout", payment.status() == PaymentStatus.CAPTURED && payment.timedOut());
		String refund = switch (payment.status()) {
			case REFUND_DUE -> "will_refund";
			case REFUNDED -> "refunded";
			default -> null;
		};
		body.put("refund", (refund != null) ? Map.of("status", refund) : null);
		return body;
	}

	private @Nullable Map<String, Object> ticket(BuyerView view, Hall hall) {
		String phase = view.phase();
		if (!view.over() && !phase.equals("paying") && !phase.equals("done")) {
			return null;
		}
		return this.reads.ticket(view.showId(), view.buyerId())
			.map((row) -> ticket(hall, row.ticketId(), row.seatId(), row.boughtAtServerMs()))
			.orElse(null);
	}

	/** A ticket, as the {@code 201} of a payment shows it. */
	static Map<String, Object> ticket(Hall hall, String ticketId, int seatId, @Nullable Long boughtAtServerMs) {
		Map<String, Object> ticket = new LinkedHashMap<>();
		ticket.put("ticketId", ticketId);
		ticket.put("seatId", seatId);
		ticket.put("row", String.valueOf(hall.rowLetter(seatId)));
		ticket.put("number", hall.number(seatId));
		ticket.put("block", hall.block(seatId));
		ticket.put("boughtAtServerMs", boughtAtServerMs);
		return ticket;
	}

	private static List<Object> changes(List<SeatChanges.Change> changes) {
		List<Object> rows = new ArrayList<>(changes.size());
		for (SeatChanges.Change change : changes) {
			rows.add(List.of(change.showTimeMs(), change.seatId(), change.state().apiName()));
		}
		return rows;
	}

	/** Admissions as {@code [showTimeMs, count]}, those at one show time together, oldest first. */
	private static List<Object> admitted(List<SeatChanges.Admitted> admissions) {
		List<Object> rows = new ArrayList<>();
		long at = Long.MIN_VALUE;
		int count = 0;
		for (SeatChanges.Admitted admission : admissions) {
			if (admission.showTimeMs() != at) {
				if (count > 0) {
					rows.add(List.of(at, count));
				}
				at = admission.showTimeMs();
				count = 0;
			}
			count++;
		}
		if (count > 0) {
			rows.add(List.of(at, count));
		}
		return rows;
	}

}
