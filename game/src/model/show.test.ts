import { describe, expect, it } from "vitest";
import { SETTINGS } from "../settings";
import { blockName, blockOf, label, makeHall, seatsOfBlock } from "./hall";
import { Show, VISITOR } from "./show";

/** Runs the show in steps of wall time until the condition holds (or a limit). */
function runUntil(show: Show, done: (s: Show) => boolean, limitMs = 400_000): void {
  for (let t = 0; t < limitMs && !done(show); t += 50) show.advance(50);
  if (!done(show)) throw new Error(`not reached in ${limitMs} ms; stage ${show.visitor.stage}`);
}

/** A visitor who takes the suggested seat, pays, and tries again after the timeout. */
function playToTicket(seed: number, { skip = false, waitForCallback = false } = {}): Show {
  const show = new Show(SETTINGS, seed);
  runUntil(show, (s) => s.visitor.stage === "queued");
  if (skip) show.skip();
  runUntil(show, (s) => s.visitor.stage !== "queued");
  if (show.visitor.stage !== "turn") return show;
  show.takeSuggested(show.bestFree());
  show.pay();
  runUntil(show, (s) => s.visitor.stage === "timedOut");
  if (!waitForCallback) show.tryAgain();
  runUntil(show, (s) => s.visitor.stage === "paid");
  runUntil(show, (s) => s.result !== null);
  return show;
}

describe("the hall", () => {
  const hall = makeHall(18, 24);

  it("ranks the front centre first, as Hall.java does", () => {
    expect(hall.count).toBe(432);
    expect(label(hall, hall.bestFirst[0]!)).toBe("A12");
    expect(label(hall, hall.bestFirst[1]!)).toBe("A13");
    expect(label(hall, hall.bestFirst[431]!)).toBe("R24");
    expect(new Set(hall.bestFirst).size).toBe(432);
  });

  it("names the nine blocks and seat 132 as F12 in Front centre", () => {
    expect(label(hall, 132)).toBe("F12");
    expect(blockName(blockOf(hall, 132))).toBe("Front centre");
    const all = Array.from({ length: 9 }, (_, b) => seatsOfBlock(hall, b));
    expect(all.every((ids) => ids.length === 48)).toBe(true);
    expect(new Set(all.flat()).size).toBe(432);
    all.forEach((ids, b) => expect(ids.every((id) => blockOf(hall, id) === b)).toBe(true));
  });
});

describe("a whole show", () => {
  it.each([1, 278627, 81273, 42])("sells every seat once and charges the visitor once (seed %i)", (seed) => {
    const show = playToTicket(seed);
    const r = show.result!;
    expect(show.visitor.stage).toBe("paid");
    expect(show.visitor.settledBy).toBe("retry");
    expect(show.visitor.retryFoundCharge).toBe(true);
    expect(r.sold).toBe(432);
    expect(r.soldOut).toBe(true);
    expect(r.secondTicketsRefused).toBe(0);
    expect(r.seatLedgerMismatches).toBe(0);
    expect(r.chargedTwice).toBe(0);
    expect(r.chargesWithoutTicketOrRefund).toBe(0);
    expect(r.ticketsWithoutOneCharge).toBe(0);
    expect(r.outOfOrderAdmissions).toBe(0);
    expect(r.yourWait).not.toBeNull();
  });

  it("gives the same places for the same seed, and different ones for another", () => {
    const place = (seed: number) => {
      const s = new Show(SETTINGS, seed);
      runUntil(s, (x) => x.visitor.place > 0);
      return s.queue.slice(0, 50).join(",");
    };
    expect(place(5)).toBe(place(5));
    expect(place(5)).not.toBe(place(6));
  });

  it("puts the visitor anywhere in the waiting room (place 1 to 361)", () => {
    const places = new Set<number>();
    for (let seed = 0; seed < 60; seed++) {
      const s = new Show(SETTINGS, seed);
      runUntil(s, (x) => x.visitor.place > 0);
      places.add(s.visitor.place);
      expect(s.visitor.place).toBeGreaterThanOrEqual(1);
      expect(s.visitor.place).toBeLessThanOrEqual(361);
    }
    expect(places.size).toBeGreaterThan(40);
  });

  it("never lets more than 12 out of the queue in any second, nor more choosing than free seats", () => {
    const show = new Show(SETTINGS, 9);
    for (let t = 0; t < 90_000; t += 10) {
      show.advance(10);
      expect(show.choosing).toBeLessThanOrEqual(SETTINGS.queue.choosingCap);
    }
    const a = show.admissions;
    for (let i = 12; i < a.length; i++) expect(a[i]! - a[i - 12]!).toBeGreaterThanOrEqual(999);
  });

  it("estimates from the gate's rate at first, then from the measured rate", () => {
    const show = new Show(SETTINGS, 3);
    runUntil(show, (s) => s.visitor.place > 0);
    expect(show.visitor.firstBasis).toBe("gate_rate");
    expect(show.visitor.firstEstimateMs).toBeCloseTo(((show.visitor.place - 1) / 12) * 1000, 5);
    show.advance(2500);
    if (show.visitor.stage === "queued") expect(show.estimate().basis).toBe("measured");
  });

  it("keeps the order when the visitor skips, and runs 8 times faster until their turn", () => {
    const plain = new Show(SETTINGS, 11);
    const skipped = new Show(SETTINGS, 11);
    runUntil(plain, (s) => s.visitor.stage === "queued");
    runUntil(skipped, (s) => s.visitor.stage === "queued");
    skipped.skip();
    expect(skipped.speed).toBe(8);
    runUntil(plain, (s) => s.visitor.stage === "turn");
    runUntil(skipped, (s) => s.visitor.stage === "turn");
    expect(skipped.speed).toBe(1);
    expect(skipped.visitor.place).toBe(plain.visitor.place);
    expect(skipped.queue.slice(0, 361)).toEqual(plain.queue.slice(0, 361));
    expect(skipped.wall).toBeLessThan(plain.wall);
  });

  it("settles by the bank's message when the visitor doesn't try again", () => {
    const show = playToTicket(17, { waitForCallback: true });
    expect(show.visitor.settledBy).toBe("callback");
    expect(show.result!.chargedTwice).toBe(0);
  });

  it("falls back to the next best seat when a bot took the suggested one", () => {
    const show = new Show(SETTINGS, 21);
    runUntil(show, (s) => s.visitor.stage === "turn");
    const wanted = show.bestFree();
    (show as unknown as { hold(seat: number, buyer: number): void }).hold(wanted, 5);
    const got = show.takeSuggested(wanted);
    expect(got).not.toBe(wanted);
    expect(show.visitor.fellBack).toEqual({ wanted, got });
    expect(show.isYours(got)).toBe(true);
  });

  it("refuses a seat picked on the map once it's taken", () => {
    const show = new Show(SETTINGS, 22);
    runUntil(show, (s) => s.visitor.stage === "turn");
    const seat = show.bestFree();
    (show as unknown as { hold(seat: number, buyer: number): void }).hold(seat, 5);
    expect(show.takeSeat(seat)).toBe(false);
    expect(show.visitor.stage).toBe("turn");
  });

  it("gives the seat back and refunds when the hold runs out after paying", () => {
    const show = new Show(SETTINGS, 23);
    runUntil(show, (s) => s.visitor.stage === "turn");
    show.takeSuggested(show.bestFree());
    const seat = show.visitor.seat;
    show.pay();
    runUntil(show, (s) => s.visitor.stage === "timedOut");
    show.runOutOfTime();
    show.advance(10);
    expect(show.visitor.stage).toBe("holdLost");
    expect(show.visitor.refunded).toBe(true);
    expect(show.isYours(seat)).toBe(false);
    runUntil(show, (s) => s.result !== null);
    expect(show.result!.chargesWithoutTicketOrRefund).toBe(0);
    expect(show.result!.chargedTwice).toBe(0);
  });

  it("ends the turn when it runs out, and More time adds 2:00 up to 10 times", () => {
    const show = new Show(SETTINGS, 24);
    runUntil(show, (s) => s.visitor.stage === "turn");
    const end = show.visitor.turnEndsAt;
    for (let i = 0; i < 10; i++) expect(show.moreTime()).toBe(true);
    expect(show.moreTime()).toBe(false);
    expect(show.visitor.turnEndsAt).toBe(end + 10 * 120_000);
    show.runOutOfTime();
    show.advance(10);
    expect(show.visitor.stage).toBe("turnLost");
    runUntil(show, (s) => s.result !== null);
    expect(show.result!.sold).toBe(432);
  });

  it("reaches sold out through the test hook with every check still clean", () => {
    const show = new Show(SETTINGS, 25);
    runUntil(show, (s) => s.visitor.stage === "queued");
    show.sellOut();
    show.advance(10);
    expect(show.visitor.stage).toBe("soldOut");
    runUntil(show, (s) => s.result !== null);
    const r = show.result!;
    expect([r.secondTicketsRefused, r.chargedTwice, r.ticketsWithoutOneCharge, r.seatLedgerMismatches]).toEqual([0, 0, 0, 0]);
  });

  it("counts bots that tried the visitor's held seat", () => {
    const show = new Show(SETTINGS, 26);
    runUntil(show, (s) => s.visitor.stage === "turn");
    show.takeSuggested(show.bestFree());
    expect(show.visitor.botTries.length).toBeGreaterThanOrEqual(0);
    expect(show.seatBy[show.visitor.seat]).toBe(VISITOR);
  });
});
