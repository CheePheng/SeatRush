package dev.seatrush.engine.seats;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.seats.TestShows.SeatRow;
import dev.seatrush.engine.seats.TestShows.TestShow;
import dev.seatrush.engine.seats.TestShows.TicketRow;
import dev.seatrush.engine.show.ManualWallClock;
import dev.seatrush.engine.show.ShowClock;
import dev.seatrush.engine.show.ShowStore;
import dev.seatrush.engine.testdb.WithTestDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.tuple;

/** Every seat operation against PostgreSQL 18 (ARCHITECTURE.md 6.3, 6.4 step 3, 6.5). */
@WithTestDatabase
@SpringBootTest
class SeatServiceTests {

	private static final long HOLD_MS = SeatSettings.STANDARD.holdMs();

	@Autowired
	private ShowStore shows;

	@Autowired
	private SeatService seats;

	@Autowired
	private SeatCheck check;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private TransactionTemplate transactions;

	private ManualWallClock wall;

	@BeforeEach
	void wallClock() {
		this.wall = new ManualWallClock();
	}

	@Test
	void aHoldTakesAFreeSeatForTwoMinutesOfShowTime() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		this.wall.advanceMs(10_000);
		HoldOutcome outcome = this.seats.hold(show.seats(), show.buyer(0), 132, false);
		HoldOutcome.Held held = (HoldOutcome.Held) outcome;
		assertThat(held.seatId()).isEqualTo(132);
		assertThat(held.heldUntilMs()).isEqualTo(10_000 + HOLD_MS);
		assertThat(held.extensionsLeft()).isEqualTo(10);
		assertThat(held.fellBack()).isFalse();
		SeatRow row = seat(show, 132);
		assertThat(row.status()).isEqualTo(SeatState.HELD);
		assertThat(row.holdId()).isEqualTo(held.holdId());
		assertThat(row.heldBy()).isEqualTo(show.buyer(0));
		assertThat(row.heldUntilMs()).isEqualTo(10_000 + HOLD_MS);
		assertThat(show.seats().changes().since(0))
			.containsExactly(new SeatChanges.Change(1, 10_000, 132, SeatState.HELD));
	}

	@Test
	void aSeatSomeoneHoldsIsATryAtATakenSeatWithTheNextBestSeatInTheAnswer() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		held(this.seats.hold(show.seats(), show.buyer(0), 12, false));
		HoldOutcome outcome = this.seats.hold(show.seats(), show.buyer(1), 12, false);
		HoldOutcome.SeatTaken taken = (HoldOutcome.SeatTaken) outcome;
		// A12 has rank 1, so the best free seat left is A13.
		assertThat(taken.nextBest()).isEqualTo(13);
		assertThat(taken.attempt()).isEqualTo(new LostAttempt(false, SeatState.HELD, show.buyer(0)));
		assertThat(show.seats().triedTakenSeats()).isEqualTo(1);
		assertThat(show.seats().races()).isZero();
		assertThat(seat(show, 12).heldBy()).isEqualTo(show.buyer(0));
	}

	@Test
	void aHoldThatHasRunOutCanBeTakenBeforeTheSweeperRuns() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		HoldOutcome.Held first = held(this.seats.hold(show.seats(), show.buyer(0), 50, false));
		this.wall.advanceMs(HOLD_MS - 1);
		assertThat(this.seats.hold(show.seats(), show.buyer(1), 50, false)).isInstanceOf(HoldOutcome.SeatTaken.class);
		this.wall.advanceMs(1);
		HoldOutcome.Held second = held(this.seats.hold(show.seats(), show.buyer(1), 50, false));
		assertThat(second.holdId()).isNotEqualTo(first.holdId());
		assertThat(seat(show, 50).heldBy()).isEqualTo(show.buyer(1));
		assertThat(show.seats().changes().since(0)).extracting(SeatChanges.Change::state)
			.containsExactly(SeatState.HELD, SeatState.HELD);
	}

	@Test
	void aBuyerHoldsOneSeatAtATime() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 1);
		held(this.seats.hold(show.seats(), show.buyer(0), 5, false));
		// A free seat: the one-hold-per-buyer index refuses it.
		assertThat(this.seats.hold(show.seats(), show.buyer(0), 6, false)).isInstanceOf(HoldOutcome.AlreadyHolding.class);
		assertThat(this.seats.hold(show.seats(), show.buyer(0), 6, true)).isInstanceOf(HoldOutcome.AlreadyHolding.class);
		// The seat the buyer already holds.
		assertThat(this.seats.hold(show.seats(), show.buyer(0), 5, false)).isInstanceOf(HoldOutcome.AlreadyHolding.class);
		assertThat(show.seats().triedTakenSeats()).isZero();
		assertThat(show.seats().races()).isZero();
		assertThat(seat(show, 6).status()).isEqualTo(SeatState.FREE);
	}

	/**
	 * A buyer who has a ticket holds no seat (added after M4's second review): the one-hold-per-buyer
	 * index covers held seats only, so a buyer whose held seat had been sold could hold another, and a
	 * payment for it was charged, then refunded. Whatever seat they ask for, free or taken, with the
	 * fallback or not, the answer is {@code already_holding}, nothing changes, and nothing is counted.
	 */
	@Test
	void aBuyerWhoHasATicketHoldsNoSeat() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		HoldOutcome.Held bought = held(this.seats.hold(show.seats(), show.buyer(0), 5, false));
		this.seats.sell(show.seats(), bought.holdId(), 5, show.buyer(0), payment(show, 0, bought.holdId(), 5));
		held(this.seats.hold(show.seats(), show.buyer(1), 7, false));
		// A free seat, with the fallback or not; a seat someone holds; the seat the buyer bought.
		assertThat(this.seats.hold(show.seats(), show.buyer(0), 6, false)).isInstanceOf(HoldOutcome.AlreadyHolding.class);
		assertThat(this.seats.hold(show.seats(), show.buyer(0), 6, true)).isInstanceOf(HoldOutcome.AlreadyHolding.class);
		assertThat(this.seats.hold(show.seats(), show.buyer(0), 7, true)).isInstanceOf(HoldOutcome.AlreadyHolding.class);
		assertThat(this.seats.hold(show.seats(), show.buyer(0), 5, false)).isInstanceOf(HoldOutcome.AlreadyHolding.class);
		assertThat(seat(show, 6).status()).isEqualTo(SeatState.FREE);
		assertThat(show.seats().triedTakenSeats()).isZero();
		assertThat(show.seats().races()).isZero();
		assertThat(show.seats().changes().since(0)).extracting(SeatChanges.Change::seatId, SeatChanges.Change::state)
			.containsExactly(tuple(5, SeatState.HELD), tuple(5, SeatState.SOLD), tuple(7, SeatState.HELD));
	}

	/**
	 * Why the seat service looks for the buyer's ticket after the hold's update, in its transaction,
	 * and not before it (added after M4's second review). The buyer's held seat is being sold by a
	 * transaction that has not committed (as a callback or the reconciler would sell it) while the
	 * buyer asks for another seat: the hold's update takes the free seat, then waits in
	 * {@code seats_one_hold_per_buyer} for the sale, since the buyer's seat it would clash with is being
	 * changed. Once the sale commits, the sold seat no longer clashes, so the update goes on; only the
	 * look that follows it, a statement of its own, sees the new ticket and rolls the hold back. A look
	 * before the update would have found no ticket.
	 */
	@Test
	void aSaleThatCommitsWhileTheHoldWaitsForItLeavesTheBuyerNoSecondSeat() throws Exception {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 1);
		HoldOutcome.Held first = held(this.seats.hold(show.seats(), show.buyer(0), 1, false));
		UUID payment = payment(show, 0, first.holdId(), 1);
		CountDownLatch sold = new CountDownLatch(1);
		CountDownLatch commit = new CountDownLatch(1);
		CompletableFuture<Void> sale = CompletableFuture.runAsync(() -> this.transactions.executeWithoutResult((status) -> {
			assertThat(this.seats.sell(show.seats(), first.holdId(), 1, show.buyer(0), payment))
				.isInstanceOf(Sale.Sold.class);
			sold.countDown();
			try {
				assertThat(commit.await(30, TimeUnit.SECONDS)).isTrue();
			}
			catch (InterruptedException ex) {
				throw new IllegalStateException(ex);
			}
		}), Thread::startVirtualThread);
		assertThat(sold.await(30, TimeUnit.SECONDS)).isTrue();
		CompletableFuture<HoldOutcome> second = CompletableFuture
			.supplyAsync(() -> this.seats.hold(show.seats(), show.buyer(0), 2, false), Thread::startVirtualThread);
		awaitAnUpdateWaitingForARowLock();
		commit.countDown();
		sale.get(30, TimeUnit.SECONDS);
		HoldOutcome outcome = second.get(30, TimeUnit.SECONDS);
		System.out.println("seat service: a hold that waited for the sale of the buyer's held seat: " + outcome
				+ "; seat 2 " + seat(show, 2).status() + "; the buyer's tickets " + tickets(show).size());
		assertThat(outcome).isInstanceOf(HoldOutcome.AlreadyHolding.class);
		assertThat(seat(show, 2).status()).isEqualTo(SeatState.FREE);
		assertThat(seat(show, 1).status()).isEqualTo(SeatState.SOLD);
		assertThat(show.seats().changes().since(0)).extracting(SeatChanges.Change::seatId, SeatChanges.Change::state)
			.containsExactly(tuple(1, SeatState.HELD), tuple(1, SeatState.SOLD));
	}

	@Test
	void aBuyersOwnHoldThatHasRunOutIsFreedBeforeTheirNextHold() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 1);
		held(this.seats.hold(show.seats(), show.buyer(0), 5, false));
		this.wall.advanceMs(HOLD_MS);
		held(this.seats.hold(show.seats(), show.buyer(0), 6, false));
		assertThat(seat(show, 5).status()).isEqualTo(SeatState.FREE);
		assertThat(show.seats().changes().since(0)).extracting(SeatChanges.Change::seatId, SeatChanges.Change::state)
			.containsExactly(tuple(5, SeatState.HELD), tuple(5, SeatState.FREE), tuple(6, SeatState.HELD));
	}

	@Test
	void theSuggestedSeatFallsBackToTheBestFreeSeatLeft() {
		// One row of five: seat 3 is the best, then 2, 4, 1 and 5.
		TestShow show = show(new Hall(1, 5), SeatSettings.STANDARD, 3);
		assertThat(this.seats.bestFreeSeat(show.seats())).hasValue(3);
		held(this.seats.hold(show.seats(), show.buyer(0), 3, false));
		assertThat(this.seats.bestFreeSeat(show.seats())).hasValue(2);
		HoldOutcome.Held fellBack = held(this.seats.hold(show.seats(), show.buyer(1), 3, true));
		assertThat(fellBack.seatId()).isEqualTo(2);
		assertThat(fellBack.fellBack()).isTrue();
		assertThat(seat(show, 2).heldBy()).isEqualTo(show.buyer(1));
		// The failed attempt at seat 3 is still counted.
		assertThat(show.seats().triedTakenSeats()).isEqualTo(1);
		// Without the fallback, a taken seat stays taken.
		HoldOutcome.SeatTaken taken = (HoldOutcome.SeatTaken) this.seats.hold(show.seats(), show.buyer(2), 3, false);
		assertThat(taken.nextBest()).isEqualTo(4);
	}

	@Test
	void theBestFreeSeatCountsAHoldThatHasRunOutAsFree() {
		TestShow show = show(new Hall(1, 5), SeatSettings.STANDARD, 1);
		held(this.seats.hold(show.seats(), show.buyer(0), 3, false));
		assertThat(this.seats.bestFreeSeat(show.seats())).hasValue(2);
		this.wall.advanceMs(HOLD_MS);
		assertThat(this.seats.bestFreeSeat(show.seats())).hasValue(3);
	}

	@Test
	void withNoFreeSeatTheAnswerIsSoldOut() {
		TestShow show = show(new Hall(1, 2), SeatSettings.STANDARD, 3);
		held(this.seats.hold(show.seats(), show.buyer(0), 1, false));
		held(this.seats.hold(show.seats(), show.buyer(1), 2, false));
		assertThat(this.seats.hold(show.seats(), show.buyer(2), 1, false)).isInstanceOf(HoldOutcome.SoldOut.class);
		assertThat(this.seats.hold(show.seats(), show.buyer(2), 1, true)).isInstanceOf(HoldOutcome.SoldOut.class);
		assertThat(this.seats.bestFreeSeat(show.seats())).isEmpty();
	}

	@Test
	void anExtensionAddsAHoldLengthUpToTheLimit() {
		TestShow show = show(Hall.STANDARD, new SeatSettings(HOLD_MS, 2, 1_000), 2);
		HoldOutcome.Held held = held(this.seats.hold(show.seats(), show.buyer(0), 7, false));
		this.wall.advanceMs(100_000);
		assertThat(this.seats.extend(show.seats(), show.buyer(0), held.holdId()))
			.isEqualTo(new ExtendOutcome.Extended(2 * HOLD_MS, 1));
		assertThat(this.seats.extend(show.seats(), show.buyer(0), held.holdId()))
			.isEqualTo(new ExtendOutcome.Extended(3 * HOLD_MS, 0));
		assertThat(this.seats.extend(show.seats(), show.buyer(0), held.holdId()))
			.isInstanceOf(ExtendOutcome.NoExtensionsLeft.class);
		assertThat(seat(show, 7).holdExtensions()).isEqualTo(2);
		assertThat(seat(show, 7).heldUntilMs()).isEqualTo(3 * HOLD_MS);
		// Another buyer cannot extend it.
		assertThat(this.seats.extend(show.seats(), show.buyer(1), held.holdId()))
			.isInstanceOf(ExtendOutcome.HoldExpired.class);
	}

	@Test
	void aHoldThatHasRunOutCannotBeExtended() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 1);
		HoldOutcome.Held held = held(this.seats.hold(show.seats(), show.buyer(0), 7, false));
		this.wall.advanceMs(HOLD_MS);
		assertThat(this.seats.extend(show.seats(), show.buyer(0), held.holdId()))
			.isInstanceOf(ExtendOutcome.HoldExpired.class);
		assertThat(this.seats.extend(show.seats(), show.buyer(0), UUID.randomUUID()))
			.isInstanceOf(ExtendOutcome.HoldExpired.class);
		assertThat(seat(show, 7).holdExtensions()).isZero();
	}

	@Test
	void aReleaseFreesTheSeatOnce() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		HoldOutcome.Held held = held(this.seats.hold(show.seats(), show.buyer(0), 9, false));
		assertThat(this.seats.release(show.seats(), show.buyer(1), held.holdId()))
			.isInstanceOf(ReleaseOutcome.HoldExpired.class);
		assertThat(this.seats.release(show.seats(), show.buyer(0), held.holdId()))
			.isEqualTo(new ReleaseOutcome.Released(9));
		assertThat(this.seats.release(show.seats(), show.buyer(0), held.holdId()))
			.isInstanceOf(ReleaseOutcome.HoldExpired.class);
		assertThat(seat(show, 9)).isEqualTo(new SeatRow(9, SeatState.FREE, null, null, null, 0, null));
		assertThat(show.seats().changes().since(0)).extracting(SeatChanges.Change::state)
			.containsExactly(SeatState.HELD, SeatState.FREE);
	}

	@Test
	void theSweepFreesOnlyHoldsThatHaveRunOut() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		held(this.seats.hold(show.seats(), show.buyer(0), 1, false));
		this.wall.advanceMs(60_000);
		held(this.seats.hold(show.seats(), show.buyer(1), 2, false));
		this.wall.advanceMs(60_000);
		assertThat(this.seats.sweep(show.seats())).containsExactly(1);
		assertThat(seat(show, 1).status()).isEqualTo(SeatState.FREE);
		assertThat(seat(show, 2).status()).isEqualTo(SeatState.HELD);
		assertThat(show.seats().changes().since(2))
			.containsExactly(new SeatChanges.Change(3, 120_000, 1, SeatState.FREE));
		assertThat(this.seats.sweep(show.seats())).isEmpty();
	}

	/**
	 * The sweep skips a seat that another transaction has locked instead of waiting for it, so it
	 * never waits for a lock while it keeps others, and a hold cannot deadlock with it (6.3;
	 * {@code ReviewHoldSweepDeadlockTests} has the deadlock that waiting allowed). The next sweep
	 * frees that seat, its hold still run out.
	 */
	@Test
	void theSweepSkipsASeatAnotherTransactionHasLockedAndTheNextSweepFreesIt() throws Exception {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		held(this.seats.hold(show.seats(), show.buyer(0), 1, false));
		held(this.seats.hold(show.seats(), show.buyer(1), 2, false));
		this.wall.advanceMs(HOLD_MS);
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch unlock = new CountDownLatch(1);
		CompletableFuture<Void> locker = CompletableFuture.runAsync(() -> this.transactions.executeWithoutResult((status) -> {
			this.jdbc.sql("SELECT seat_id FROM seats WHERE show_id = :showId AND seat_id = 1 FOR UPDATE")
				.param("showId", show.id())
				.query(Integer.class)
				.single();
			locked.countDown();
			try {
				assertThat(unlock.await(60, TimeUnit.SECONDS)).isTrue();
			}
			catch (InterruptedException ex) {
				throw new IllegalStateException(ex);
			}
		}), Thread::startVirtualThread);
		try {
			assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();
			CompletableFuture<List<Integer>> sweep = CompletableFuture.supplyAsync(() -> this.seats.sweep(show.seats()),
					Thread::startVirtualThread);
			assertThat(sweep.get(10, TimeUnit.SECONDS)).as("the sweep, seat 1 locked by another transaction")
				.containsExactly(2);
		}
		finally {
			unlock.countDown();
		}
		locker.get(30, TimeUnit.SECONDS);
		assertThat(seat(show, 1).status()).isEqualTo(SeatState.HELD);
		assertThat(this.seats.sweep(show.seats())).containsExactly(1);
		assertThat(show.seats().changes().since(2)).extracting(SeatChanges.Change::seatId, SeatChanges.Change::state)
			.containsExactly(tuple(2, SeatState.FREE), tuple(1, SeatState.FREE));
	}

	@Test
	void aSaleSellsTheHeldSeatAndIssuesItsTicket() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 1);
		HoldOutcome.Held held = held(this.seats.hold(show.seats(), show.buyer(0), 132, false));
		this.wall.advanceMs(30_000);
		UUID payment = payment(show, 0, held.holdId(), 132);
		Sale.Sold sold = (Sale.Sold) this.seats.sell(show.seats(), held.holdId(), 132, show.buyer(0), payment);
		assertThat(sold.ticket().id()).matches("[2-9A-HJ-NP-Z]{3}-F12");
		assertThat(sold.ticket().issuedAtMs()).isEqualTo(30_000);
		SeatRow row = seat(show, 132);
		assertThat(row.status()).isEqualTo(SeatState.SOLD);
		assertThat(row.soldTo()).isEqualTo(show.buyer(0));
		assertThat(tickets(show)).containsExactly(new TicketRow(132, sold.ticket().id(), show.buyer(0), payment, 30_000));
		assertThat(show.seats().changes().since(1))
			.containsExactly(new SeatChanges.Change(2, 30_000, 132, SeatState.SOLD));
		SeatCheckResult result = this.check.check(show.seats());
		assertThat(result.sold()).isEqualTo(1);
		assertThat(result.clean()).isTrue();
		// A sold seat cannot be held, extended or released.
		assertThat(this.seats.extend(show.seats(), show.buyer(0), held.holdId())).isInstanceOf(ExtendOutcome.HoldExpired.class);
		assertThat(this.seats.release(show.seats(), show.buyer(0), held.holdId())).isInstanceOf(ReleaseOutcome.HoldExpired.class);
	}

	@Test
	void aHoldPastItsTimeThatNothingHasSweptOrTakenCanStillBeSold() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 1);
		HoldOutcome.Held held = held(this.seats.hold(show.seats(), show.buyer(0), 3, false));
		this.wall.advanceMs(HOLD_MS + 5_000);
		assertThat(this.seats.sell(show.seats(), held.holdId(), 3, show.buyer(0), payment(show, 0, held.holdId(), 3)))
			.isInstanceOf(Sale.Sold.class);
	}

	@Test
	void aSaleFindsTheHoldGoneOnceItWasSweptOrTaken() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		HoldOutcome.Held swept = held(this.seats.hold(show.seats(), show.buyer(0), 3, false));
		this.wall.advanceMs(HOLD_MS);
		this.seats.sweep(show.seats());
		assertThat(this.seats.sell(show.seats(), swept.holdId(), 3, show.buyer(0), UUID.randomUUID()))
			.isInstanceOf(Sale.HoldGone.class);
		HoldOutcome.Held lost = held(this.seats.hold(show.seats(), show.buyer(0), 4, false));
		this.wall.advanceMs(HOLD_MS);
		held(this.seats.hold(show.seats(), show.buyer(1), 4, false));
		assertThat(this.seats.sell(show.seats(), lost.holdId(), 4, show.buyer(0), UUID.randomUUID()))
			.isInstanceOf(Sale.HoldGone.class);
		assertThat(seat(show, 4).heldBy()).isEqualTo(show.buyer(1));
		assertThat(tickets(show)).isEmpty();
		assertThat(show.seats().changes().since(0)).extracting(SeatChanges.Change::state).doesNotContain(SeatState.SOLD);
	}

	/**
	 * Layer 2 (6.5): a ticket already on a seat that is not sold, as if layer 1 had failed. The sale
	 * of a real hold on that seat is refused by tickets_one_per_seat, rolled back, and counted.
	 */
	@Test
	void aSecondTicketForASeatIsRefusedRolledBackAndCounted() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		plantTicket(show, 20, show.buyer(1));
		HoldOutcome.Held held = held(this.seats.hold(show.seats(), show.buyer(0), 20, false));
		UUID payment = payment(show, 0, held.holdId(), 20);
		assertThatExceptionOfType(TicketRefusedException.class)
			.isThrownBy(() -> this.seats.sell(show.seats(), held.holdId(), 20, show.buyer(0), payment))
			.satisfies((ex) -> assertThat(ex.reason()).isEqualTo(TicketRefusedException.Reason.SEAT_HAS_TICKET));
		assertThat(show.seats().secondTicketsRefused()).isEqualTo(1);
		SeatRow row = seat(show, 20);
		assertThat(row.status()).isEqualTo(SeatState.HELD);
		assertThat(row.soldTo()).isNull();
		assertThat(tickets(show)).extracting(TicketRow::buyerId).containsExactly(show.buyer(1));
		assertThat(show.seats().changes().since(0)).extracting(SeatChanges.Change::state).containsExactly(SeatState.HELD);
		SeatCheckResult result = this.check.check(show.seats());
		assertThat(result.secondTicketsRefused()).isEqualTo(1);
		assertThat(result.ticketsWithoutTheirSale()).isEqualTo(1);
		assertThat(result.clean()).isFalse();
	}

	/**
	 * Layer 2's {@code tickets_one_per_buyer}. Since M4's second review the seat service gives a buyer
	 * who has a ticket no hold ({@link #aBuyerWhoHasATicketHoldsNoSeat}), so the second hold is planted
	 * past it, as a failure of that check would leave it.
	 */
	@Test
	void aBuyerGetsOneTicket() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 1);
		HoldOutcome.Held first = held(this.seats.hold(show.seats(), show.buyer(0), 1, false));
		this.seats.sell(show.seats(), first.holdId(), 1, show.buyer(0), payment(show, 0, first.holdId(), 1));
		UUID second = plantHold(show, show.buyer(0), 2);
		UUID payment = payment(show, 0, second, 2);
		assertThatExceptionOfType(TicketRefusedException.class)
			.isThrownBy(() -> this.seats.sell(show.seats(), second, 2, show.buyer(0), payment))
			.satisfies((ex) -> assertThat(ex.reason()).isEqualTo(TicketRefusedException.Reason.BUYER_HAS_TICKET));
		assertThat(seat(show, 2).status()).isEqualTo(SeatState.HELD);
		assertThat(show.seats().secondTicketsRefused()).isZero();
	}

	@Test
	void aPaymentGetsOneTicket() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		HoldOutcome.Held first = held(this.seats.hold(show.seats(), show.buyer(0), 1, false));
		UUID payment = payment(show, 0, first.holdId(), 1);
		this.seats.sell(show.seats(), first.holdId(), 1, show.buyer(0), payment);
		HoldOutcome.Held second = held(this.seats.hold(show.seats(), show.buyer(1), 2, false));
		assertThatExceptionOfType(TicketRefusedException.class)
			.isThrownBy(() -> this.seats.sell(show.seats(), second.holdId(), 2, show.buyer(1), payment))
			.satisfies((ex) -> assertThat(ex.reason()).isEqualTo(TicketRefusedException.Reason.PAYMENT_HAS_TICKET));
		assertThat(show.seats().secondTicketsRefused()).isZero();
	}

	/** The sale step joins the caller's transaction, as it will inside settle() (M3). */
	@Test
	void theSaleIsPartOfTheCallersTransaction() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 1);
		HoldOutcome.Held held = held(this.seats.hold(show.seats(), show.buyer(0), 1, false));
		UUID payment = payment(show, 0, held.holdId(), 1);
		this.transactions.executeWithoutResult((status) -> {
			assertThat(this.seats.sell(show.seats(), held.holdId(), 1, show.buyer(0), payment))
				.isInstanceOf(Sale.Sold.class);
			status.setRollbackOnly();
		});
		assertThat(seat(show, 1).status()).isEqualTo(SeatState.HELD);
		assertThat(tickets(show)).isEmpty();
		// A change rolled back never reaches the stream.
		assertThat(show.seats().changes().since(0)).extracting(SeatChanges.Change::state).containsExactly(SeatState.HELD);
	}

	@Test
	void holdsExtensionsReleasesAndSweepsRunTheirOwnTransactions() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 1);
		this.transactions.executeWithoutResult((status) -> {
			assertThatIllegalStateException().isThrownBy(() -> this.seats.hold(show.seats(), show.buyer(0), 1, false));
			assertThatIllegalStateException().isThrownBy(() -> this.seats.extend(show.seats(), show.buyer(0), UUID.randomUUID()));
			assertThatIllegalStateException().isThrownBy(() -> this.seats.release(show.seats(), show.buyer(0), UUID.randomUUID()));
			assertThatIllegalStateException().isThrownBy(() -> this.seats.sweep(show.seats()));
		});
	}

	@Test
	void aSeatOutsideTheHallIsRefused() {
		TestShow show = show(new Hall(2, 5), SeatSettings.STANDARD, 1);
		assertThatIllegalArgumentException().isThrownBy(() -> this.seats.hold(show.seats(), show.buyer(0), 11, false));
		assertThatIllegalArgumentException().isThrownBy(() -> this.seats.hold(show.seats(), show.buyer(0), 0, false));
	}

	/** An attempt that started before the hold that beat it committed is a race (6.3). */
	@Test
	void anAttemptThatStartedBeforeTheWinningHoldCommittedIsARace() {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		long started = System.nanoTime();
		held(this.seats.hold(show.seats(), show.buyer(0), 40, false));
		HoldOutcome.SeatTaken lost = (HoldOutcome.SeatTaken) this.seats.hold(show.seats(), show.buyer(1), 40, false,
				started);
		assertThat(lost.attempt().race()).isTrue();
		assertThat(lost.attempt().seenHolder()).isEqualTo(show.buyer(0));
		assertThat(show.seats().races()).isEqualTo(1);
		assertThat(show.seats().triedTakenSeats()).isZero();
	}

	/**
	 * A race decided by PostgreSQL's row lock: another transaction holds seat 41 without committing,
	 * so the attempt reads the seat as free, then its update waits for that lock. Once the other
	 * transaction commits, PostgreSQL checks the update's WHERE again on the newest row and finds the
	 * seat taken. The attempt saw the seat free, so it counts as a race.
	 */
	@Test
	void anAttemptThatReadTheSeatFreeAndLostTheRowLockIsARace() throws Exception {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch commit = new CountDownLatch(1);
		CompletableFuture<Void> winner = CompletableFuture.runAsync(() -> this.transactions.executeWithoutResult((status) -> {
			this.jdbc.sql(SeatService.HOLD)
				.param("holdId", UUID.randomUUID())
				.param("buyerId", show.buyer(0))
				.param("now", 0)
				.param("holdMs", HOLD_MS)
				.param("showId", show.id())
				.param("seatId", 41)
				.update();
			locked.countDown();
			try {
				assertThat(commit.await(30, TimeUnit.SECONDS)).isTrue();
			}
			catch (InterruptedException ex) {
				throw new IllegalStateException(ex);
			}
		}), Thread::startVirtualThread);
		assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();
		CompletableFuture<HoldOutcome> loser = CompletableFuture.supplyAsync(
				() -> this.seats.hold(show.seats(), show.buyer(1), 41, false), Thread::startVirtualThread);
		awaitAnUpdateWaitingForARowLock();
		commit.countDown();
		winner.get(30, TimeUnit.SECONDS);
		HoldOutcome.SeatTaken lost = (HoldOutcome.SeatTaken) loser.get(30, TimeUnit.SECONDS);
		assertThat(lost.attempt()).isEqualTo(new LostAttempt(true, SeatState.FREE, null));
		assertThat(show.seats().races()).isEqualTo(1);
		assertThat(show.seats().triedTakenSeats()).isZero();
		assertThat(seat(show, 41).heldBy()).isEqualTo(show.buyer(0));
	}

	/**
	 * Why a hold frees the buyer's own hold that has run out in a transaction of its own, committed
	 * before the hold (6.3). Two buyers, each going for the other's seat once both holds have run out:
	 * in one transaction per hold, each keeps the lock on the seat it freed while its hold waits for
	 * the other's lock, a deadlock that PostgreSQL ends by aborting one of them (SQLSTATE 40P01). The
	 * service frees first and commits, so neither hold keeps a seat while it waits for the other's,
	 * and both succeed.
	 */
	@Test
	void freeingTheBuyersOwnExpiredHoldInsideTheHoldsTransactionWouldDeadlock() throws Exception {
		TestShow show = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		held(this.seats.hold(show.seats(), show.buyer(0), 1, false));
		held(this.seats.hold(show.seats(), show.buyer(1), 2, false));
		this.wall.advanceMs(HOLD_MS);
		CountDownLatch bothFreed = new CountDownLatch(2);
		List<CompletableFuture<Void>> holds = List.of(
				CompletableFuture.runAsync(() -> holdInOneTransaction(show, show.buyer(0), 2, bothFreed),
						Thread::startVirtualThread),
				CompletableFuture.runAsync(() -> holdInOneTransaction(show, show.buyer(1), 1, bothFreed),
						Thread::startVirtualThread));
		List<String> failures = new ArrayList<>();
		for (CompletableFuture<Void> hold : holds) {
			try {
				hold.get(60, TimeUnit.SECONDS);
			}
			catch (ExecutionException ex) {
				failures.add(sqlState(ex.getCause()));
			}
		}
		assertThat(failures).as("SQLSTATE of the aborted hold").containsExactly("40P01");

		TestShow again = show(Hall.STANDARD, SeatSettings.STANDARD, 2);
		held(this.seats.hold(again.seats(), again.buyer(0), 1, false));
		held(this.seats.hold(again.seats(), again.buyer(1), 2, false));
		this.wall.advanceMs(HOLD_MS);
		CompletableFuture<HoldOutcome> first = CompletableFuture
			.supplyAsync(() -> this.seats.hold(again.seats(), again.buyer(0), 2, false), Thread::startVirtualThread);
		CompletableFuture<HoldOutcome> second = CompletableFuture
			.supplyAsync(() -> this.seats.hold(again.seats(), again.buyer(1), 1, false), Thread::startVirtualThread);
		assertThat(first.get(60, TimeUnit.SECONDS)).isInstanceOf(HoldOutcome.Held.class);
		assertThat(second.get(60, TimeUnit.SECONDS)).isInstanceOf(HoldOutcome.Held.class);
	}

	/** The buyer's own expired hold freed, then the hold, in one transaction: what the service avoids. */
	private void holdInOneTransaction(TestShow show, UUID buyer, int seatId, CountDownLatch bothFreed) {
		long now = show.seats().clock().nowMs();
		this.transactions.executeWithoutResult((status) -> {
			this.jdbc.sql(SeatService.FREE_OWN_EXPIRED_HOLD)
				.param("showId", show.id())
				.param("buyerId", buyer)
				.param("now", now)
				.query(Integer.class)
				.list();
			bothFreed.countDown();
			try {
				assertThat(bothFreed.await(30, TimeUnit.SECONDS)).isTrue();
			}
			catch (InterruptedException ex) {
				throw new IllegalStateException(ex);
			}
			this.jdbc.sql(SeatService.HOLD)
				.param("holdId", UUID.randomUUID())
				.param("buyerId", buyer)
				.param("now", now)
				.param("holdMs", HOLD_MS)
				.param("showId", show.id())
				.param("seatId", seatId)
				.update();
		});
	}

	private static String sqlState(Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof SQLException sql) {
				return sql.getSQLState();
			}
		}
		return "no SQLSTATE: " + failure;
	}

	private void awaitAnUpdateWaitingForARowLock() throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
		while (System.nanoTime() < deadline) {
			long waiting = this.jdbc.sql("""
					SELECT count(*) FROM pg_stat_activity
					 WHERE wait_event_type = 'Lock' AND query LIKE '%UPDATE seats%'""")
				.query(Long.class)
				.single();
			if (waiting > 0) {
				return;
			}
			Thread.sleep(10);
		}
		throw new AssertionError("No hold waited for the row lock within 30 s");
	}

	private TestShow show(Hall hall, SeatSettings settings, int buyers) {
		return TestShows.create(this.shows, this.seats, hall, new ShowClock(this.wall), settings, buyers);
	}

	private SeatRow seat(TestShow show, int seatId) {
		return TestShows.seat(this.jdbc, show.id(), seatId);
	}

	private List<TicketRow> tickets(TestShow show) {
		return TestShows.tickets(this.jdbc, show.id());
	}

	/** A ticket written straight into the table, past the booking code: a layer-1 failure. */
	private void plantTicket(TestShow show, int seatId, UUID buyerId) {
		this.jdbc.sql("""
				INSERT INTO tickets (show_id, seat_id, id, buyer_id, payment_id, issued_at_ms)
				VALUES (:showId, :seatId, 'PLT-X1', :buyerId, :paymentId, 0)""")
			.param("showId", show.id())
			.param("seatId", seatId)
			.param("buyerId", buyerId)
			.param("paymentId", TestShows.standInPayment(this.jdbc, show.id(), buyerId, null, seatId))
			.update();
	}

	/** A hold written straight into a free seat's row, past the seat service: a layer-1 failure. */
	private UUID plantHold(TestShow show, UUID buyerId, int seatId) {
		UUID holdId = UUID.randomUUID();
		int planted = this.jdbc.sql("""
				UPDATE seats
				   SET status = 'HELD', hold_id = :holdId, held_by = :buyerId,
				       held_until_ms = :heldUntilMs, hold_extensions = 0
				 WHERE show_id = :showId AND seat_id = :seatId AND status = 'FREE'""")
			.param("holdId", holdId)
			.param("buyerId", buyerId)
			.param("heldUntilMs", show.seats().clock().nowMs() + HOLD_MS)
			.param("showId", show.id())
			.param("seatId", seatId)
			.update();
		assertThat(planted).isEqualTo(1);
		return holdId;
	}

	/** A stand-in payment to sell with: since V3 a ticket refers to its payment. */
	private UUID payment(TestShow show, int buyer, UUID holdId, int seatId) {
		return TestShows.standInPayment(this.jdbc, show.id(), show.buyer(buyer), holdId, seatId);
	}

	private static HoldOutcome.Held held(HoldOutcome outcome) {
		assertThat(outcome).isInstanceOf(HoldOutcome.Held.class);
		return (HoldOutcome.Held) outcome;
	}

}
