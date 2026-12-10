// One show, played in the browser: a small model of the Java engine's rules (ARCHITECTURE.md 6.1 to 6.6
// and Section 8), with the numbers of shared/show-settings.json. The engine itself runs in CI only
// (D39); this model makes the same kinds of decisions so the game can run as plain files.
//
// Time is the show's own clock (show time, in ms). It runs at wall-clock speed, or 8 times faster while
// the visitor skips the wait. The page moves it forward with advance(); while the page is hidden it
// doesn't, so the whole show pauses.

import type { Settings } from "../settings";
import { type Hall, blockOf, label, makeHall } from "./hall";
import { type Random, between, shuffle, stream } from "./random";

export const VISITOR = 0;

const FREE = 0;
const HELD = 1;
const SOLD = 2;

/** The model's step, in show time. Every rule below is checked at each step. */
export const STEP_MS = 10;
/** How long Pretend Bank takes to answer a payment it isn't told to hold back (the model's figure). */
export const BANK_ANSWER_MS = 200;
/** How long the retry's look-up of the payment key takes (the model's figure). */
export const BANK_CHECK_MS = 600;

export type Stage =
  | "waiting"
  | "queued"
  | "turn"
  | "held"
  | "paying"
  | "timedOut"
  | "checking"
  | "paid"
  | "turnLost"
  | "holdLost"
  | "soldOut";

export type EstimateBasis = "gate_rate" | "measured" | "none";

export type SettledBy = "retry" | "callback";

const enum BotState {
  NotArrived,
  Queued,
  Choosing,
  Paying,
  Bought,
  GaveUp,
  NoSeat,
  Stopped,
}

interface Bot {
  arrivalMs: number;
  thinkMs: number;
  /** u, in [0, 1): the first pick is the seat at position u squared of the snapshot. */
  choice: number;
  staged: boolean;
  retryMs: number;
  state: BotState;
}

interface TimedEvent {
  at: number;
  seq: number;
  run: () => void;
}

interface Charge {
  buyer: number;
  key: string;
  refunded: boolean;
}

export interface Ticket {
  seat: number;
  code: string;
  /** The visitor's own clock when the ticket was bought. */
  boughtAt: Date;
}

export interface ShowResult {
  seats: number;
  sold: number;
  soldOut: boolean;
  /** Wall-clock time from doors open to the last seat sold (or to the bots' stop). */
  durationWallMs: number;
  /** Whether any of it was fast-forwarded. */
  fastForwarded: boolean;
  secondTicketsRefused: number;
  seatLedgerMismatches: number;
  chargedTwice: number;
  chargesWithoutTicketOrRefund: number;
  ticketsWithoutOneCharge: number;
  outOfOrderAdmissions: number;
  triedTakenSeats: number;
  paymentsRetried: number;
  yourWait: { estimateMs: number | null; actualMs: number; skipped: boolean } | null;
}

export interface Visitor {
  stage: Stage;
  /** Place in the queue, from 1; 0 until the doors open. */
  place: number;
  firstEstimateMs: number | null;
  firstBasis: EstimateBasis;
  admittedAt: number | null;
  skipped: boolean;
  turnEndsAt: number;
  turnExtensions: number;
  turnLeftAtHold: number;
  seat: number;
  holdEndsAt: number;
  holdExtensions: number;
  /** Set when the suggested seat went to a bot and the visitor got the next best. */
  fellBack: { wanted: number; got: number } | null;
  payKey: string | null;
  payStartedAt: number;
  settledBy: SettledBy | null;
  retryFoundCharge: boolean;
  triedAgain: boolean;
  /** Bots that tried for the visitor's seat while it was held, and when (show time). */
  botTries: number[];
  refunded: boolean;
  ticket: Ticket | null;
}

class EventQueue {
  private items: TimedEvent[] = [];
  private seq = 0;

  get size(): number {
    return this.items.length;
  }

  push(at: number, run: () => void): void {
    const item = { at, seq: this.seq++, run };
    const items = this.items;
    items.push(item);
    let i = items.length - 1;
    while (i > 0) {
      const parent = (i - 1) >> 1;
      if (!before(items[i]!, items[parent]!)) break;
      [items[i], items[parent]] = [items[parent]!, items[i]!];
      i = parent;
    }
  }

  /** The next event due at or before t, or undefined. */
  popDue(t: number): TimedEvent | undefined {
    const items = this.items;
    if (items.length === 0 || items[0]!.at > t) return undefined;
    const top = items[0]!;
    const last = items.pop()!;
    if (items.length > 0) {
      items[0] = last;
      let i = 0;
      for (;;) {
        const l = 2 * i + 1;
        const r = l + 1;
        let m = i;
        if (l < items.length && before(items[l]!, items[m]!)) m = l;
        if (r < items.length && before(items[r]!, items[m]!)) m = r;
        if (m === i) break;
        [items[i], items[m]] = [items[m]!, items[i]!];
        i = m;
      }
    }
    return top;
  }
}

function before(a: TimedEvent, b: TimedEvent): boolean {
  return a.at < b.at || (a.at === b.at && a.seq < b.seq);
}

const DONE: ReadonlySet<Stage> = new Set<Stage>(["paid", "turnLost", "holdLost", "soldOut"]);

const CODE_LETTERS = "ACDEFHJKLMNPQRTUVWXY3479";

export class Show {
  readonly settings: Settings;
  readonly hall: Hall;
  readonly seed: number;

  /** Show time, ms. */
  now = 0;
  /** 1, or the fast-forward speed while the visitor skips. */
  speed = 1;
  /** Wall-clock time the show has run (hidden time not counted). */
  wall = 0;

  readonly seatStatus: Uint8Array;
  readonly seatBy: Int32Array;
  readonly seatUntil: Float64Array;
  /** Seats free now (a hold that has run out is released at once, so it counts here). */
  free: number;
  sold = 0;
  /** Bumped whenever a seat changes, so the page knows when to redraw the map. */
  seatVersion = 0;

  readonly visitor: Visitor;
  doorsOpen = false;
  doorsOpenWall = 0;
  /** Buyer ids in place order; places start at 1, so a buyer's place is its index plus 1. */
  readonly queue: number[] = [];
  /** How many buyers the gate has let out of the queue. */
  head = 0;
  /** Show times of every admission, in order. */
  readonly admissions: number[] = [];
  choosing = 0;
  botsStopped = false;
  soldOutWall: number | null = null;
  result: ShowResult | null = null;

  /** Counts for the result. */
  triedTakenSeats = 0;
  botAttemptsOnHeldSeats = 0;
  paymentsRetried = 0;
  secondTicketsRefused = 0;

  private readonly bots: Bot[];
  private readonly waitingRoom: number;
  private nextArrival: number;
  private nextTokenAt: number;
  private readonly tokenMs: number;
  private snapshot: number[] = [];
  private snapshotAt = -Infinity;
  private readonly events = new EventQueue();
  private payingBots = 0;
  private readonly placeOf: Int32Array;
  private readonly ticketBySeat: Int32Array;
  private readonly charges = new Map<string, Charge>();
  private readonly codes: Random;

  constructor(settings: Settings, seed: number) {
    this.settings = settings;
    this.seed = seed >>> 0;
    this.hall = makeHall(settings.hall.rows, settings.hall.seatsPerRow);
    const seats = this.hall.count + 1;
    this.seatStatus = new Uint8Array(seats);
    this.seatBy = new Int32Array(seats).fill(-1);
    this.seatUntil = new Float64Array(seats);
    this.ticketBySeat = new Int32Array(seats).fill(-1);
    this.free = this.hall.count;

    const b = settings.bots;
    const doors = settings.queue.doorsOpenAtMs;
    this.waitingRoom = Math.min(b.waitingAtDoors, b.count);
    const arriving = b.count - this.waitingRoom;
    this.bots = [];
    for (let i = 0; i < b.count; i++) {
      const plan = stream(this.seed, 1000 + i);
      const later = i - this.waitingRoom;
      this.bots.push({
        // The waiting room's bots are there at doors open; the rest arrive evenly over the next minute.
        arrivalMs: later < 0 ? -1 : doors + Math.floor(((later + 1) * b.arrivalsOverMs) / arriving),
        thinkMs: between(plan, b.thinkMinMs, b.thinkMaxMs),
        choice: plan(),
        staged: plan() * 100 < b.stagedPaymentsPer100,
        retryMs: between(plan, b.retryMinMs, b.retryMaxMs),
        state: BotState.NotArrived,
      });
    }
    this.placeOf = new Int32Array(b.count + 1);
    this.nextArrival = this.waitingRoom;
    this.tokenMs = 1000 / settings.queue.gateRatePerSec;
    this.nextTokenAt = doors;
    this.codes = stream(this.seed, 7);

    this.visitor = {
      stage: "waiting",
      place: 0,
      firstEstimateMs: null,
      firstBasis: "gate_rate",
      admittedAt: null,
      skipped: false,
      turnEndsAt: 0,
      turnExtensions: 0,
      turnLeftAtHold: 0,
      seat: 0,
      holdEndsAt: 0,
      holdExtensions: 0,
      fellBack: null,
      payKey: null,
      payStartedAt: 0,
      settledBy: null,
      retryFoundCharge: false,
      triedAgain: false,
      botTries: [],
      refunded: false,
      ticket: null,
    };
  }

  // ---- The clock -------------------------------------------------------------------------------

  /** Moves the show on by a span of wall-clock time. */
  advance(wallMs: number): void {
    let left = wallMs;
    while (left > 0) {
      const wallStep = Math.min(left, STEP_MS / this.speed);
      left -= wallStep;
      this.wall += wallStep;
      this.step(this.now + wallStep * this.speed);
    }
  }

  private step(t: number): void {
    this.now = t;
    const s = this.settings;
    if (!this.doorsOpen && t >= s.queue.doorsOpenAtMs) this.openDoors();
    if (this.doorsOpen) this.arrive(t);
    for (let e = this.events.popDue(t); e; e = this.events.popDue(t)) e.run();
    if (t - this.snapshotAt >= s.bots.snapshotEveryMs) this.takeSnapshot();
    this.checkVisitorTimers(t);
    if (this.doorsOpen) this.gate(t);
    this.checkEnd();
  }

  private openDoors(): void {
    this.doorsOpen = true;
    this.doorsOpenWall = this.wall;
    // The visitor enters the waiting room first, then the bots; the room is shuffled at doors open.
    const room = [VISITOR];
    for (let i = 1; i <= this.waitingRoom; i++) room.push(i);
    shuffle(room, stream(this.seed, 0));
    for (const id of room) this.join(id);
    const v = this.visitor;
    v.stage = "queued";
    const first = this.estimate();
    v.firstEstimateMs = first.ms;
    v.firstBasis = first.basis;
  }

  private join(id: number): void {
    this.queue.push(id);
    this.placeOf[id] = this.queue.length;
    if (id === VISITOR) this.visitor.place = this.queue.length;
    else this.bots[id - 1]!.state = BotState.Queued;
  }

  private arrive(t: number): void {
    while (this.nextArrival < this.bots.length && !this.botsStopped) {
      const bot = this.bots[this.nextArrival]!;
      if (bot.arrivalMs > t) break;
      this.nextArrival++;
      this.join(this.nextArrival);
    }
  }

  private takeSnapshot(): void {
    this.snapshotAt = this.now;
    this.snapshot = this.hall.bestFirst.filter((id) => this.seatStatus[id] === FREE);
  }

  // ---- The gate (6.2) ---------------------------------------------------------------------------

  private gate(t: number): void {
    const q = this.settings.queue;
    while (this.head < this.queue.length && t >= this.nextTokenAt) {
      if (this.choosing >= q.choosingCap || this.free <= this.choosing) return;
      const id = this.queue[this.head++]!;
      if (id !== VISITOR && this.botsStopped) continue;
      // An admission within a step of its token's due time happens at that due time, and the next token
      // comes due a twelfth of a second later, so the rate stays at 12 a second and no second holds
      // more; an admission after the gate waited (for seats or the choosing cap) is timed from itself.
      const at = t - this.nextTokenAt < STEP_MS ? this.nextTokenAt : t;
      this.nextTokenAt = at + this.tokenMs;
      this.admissions.push(at);
      this.choosing++;
      if (id === VISITOR) this.admitVisitor(at);
      else this.admitBot(id, at);
      return;
    }
  }

  /** The wait estimate (6.2): place ahead divided by the gate's measured rate. */
  estimate(): { ms: number | null; basis: EstimateBasis } {
    const q = this.settings.queue;
    const ahead = this.ahead();
    const since = this.now - q.doorsOpenAtMs;
    if (since < q.estimateMinHistoryMs) {
      return { ms: (ahead / q.gateRatePerSec) * 1000, basis: "gate_rate" };
    }
    const windowMs = Math.min(q.estimateWindowMs, since);
    const from = this.now - windowMs;
    let n = 0;
    for (let i = this.admissions.length - 1; i >= 0 && this.admissions[i]! >= from; i--) n++;
    if (n === 0) return { ms: null, basis: "none" };
    return { ms: ahead / (n / windowMs), basis: "measured" };
  }

  /** Buyers ahead of the visitor in the queue. */
  ahead(): number {
    const v = this.visitor;
    if (v.place === 0) return 0;
    return Math.max(0, v.place - 1 - this.head);
  }

  /** Buyers behind the visitor in the queue. */
  behind(): number {
    const v = this.visitor;
    if (v.place === 0) return 0;
    return this.queue.length - v.place;
  }

  /** Whether the seats may run out before the visitor's turn. */
  likelySoldOutBeforeYou(): boolean {
    return this.ahead() >= this.hall.count - this.sold;
  }

  // ---- Bots (Section 8) -------------------------------------------------------------------------

  private admitBot(id: number, t: number): void {
    const bot = this.bots[id - 1]!;
    bot.state = BotState.Choosing;
    this.events.push(t + bot.thinkMs, () => this.botPicks(id, 0, -1, new Set()));
  }

  private botPicks(id: number, attempt: number, lastRank: number, tried: Set<number>): void {
    const bot = this.bots[id - 1]!;
    if (this.botsStopped) return this.botLeaves(bot, BotState.Stopped);
    const seat = this.pickFromSnapshot(bot, attempt, lastRank, tried);
    if (seat < 0) return this.botLeaves(bot, BotState.NoSeat);
    tried.add(seat);
    if (this.seatStatus[seat] === FREE) {
      this.hold(seat, id);
      this.choosing--;
      bot.state = BotState.Paying;
      this.payingBots++;
      this.botPays(id, bot);
      return;
    }
    // A failed attempt, counted from the attempt's own look at the seat.
    this.triedTakenSeats++;
    if (this.seatStatus[seat] === HELD) {
      this.botAttemptsOnHeldSeats++;
      if (this.seatBy[seat] === VISITOR) this.visitor.botTries.push(this.now);
    }
    if (attempt + 1 < this.settings.bots.maxAttempts) {
      this.botPicks(id, attempt + 1, this.hall.rank[seat]!, tried);
    } else {
      this.botLeaves(bot, BotState.GaveUp);
    }
  }

  private pickFromSnapshot(bot: Bot, attempt: number, lastRank: number, tried: Set<number>): number {
    const snap = this.snapshot;
    if (snap.length === 0) return -1;
    if (attempt === 0) return snap[Math.floor(bot.choice * bot.choice * snap.length)]!;
    for (const id of snap) if (this.hall.rank[id]! > lastRank && !tried.has(id)) return id;
    for (const id of snap) if (!tried.has(id)) return id;
    return -1;
  }

  private botLeaves(bot: Bot, state: BotState): void {
    bot.state = state;
    this.choosing--;
  }

  private botPays(id: number, bot: Bot): void {
    const key = `bot-${id}`;
    const p = this.settings.payments;
    const seat = this.seatOf(id);
    if (!bot.staged) {
      this.events.push(this.now + BANK_ANSWER_MS, () => {
        this.bankCharge(key, id);
        this.botBuys(id, bot, seat, key);
      });
      return;
    }
    // Staged: the bank takes the money but holds back its answer until the server stops waiting; the
    // bot retries with the same key, and the bank returns the first payment instead of a new one.
    this.events.push(this.now + BANK_ANSWER_MS, () => this.bankCharge(key, id));
    this.events.push(this.now + p.readTimeoutMs, () => {
      this.paymentsRetried++;
      this.events.push(this.now + bot.retryMs, () => {
        this.bankCharge(key, id);
        this.botBuys(id, bot, seat, key);
      });
    });
  }

  private botBuys(id: number, bot: Bot, seat: number, key: string): void {
    this.payingBots--;
    if (this.sell(seat, id, key)) bot.state = BotState.Bought;
  }

  private seatOf(buyer: number): number {
    for (let id = 1; id <= this.hall.count; id++) {
      if (this.seatBy[id] === buyer && this.seatStatus[id] === HELD) return id;
    }
    return -1;
  }

  // ---- Seats (6.3, 6.5) -------------------------------------------------------------------------

  private hold(seat: number, buyer: number): void {
    this.seatStatus[seat] = HELD;
    this.seatBy[seat] = buyer;
    this.seatUntil[seat] = this.now + this.settings.timers.holdMs;
    this.free--;
    this.seatVersion++;
  }

  private release(seat: number): void {
    this.seatStatus[seat] = FREE;
    this.seatBy[seat] = -1;
    this.free++;
    this.seatVersion++;
  }

  /** Sells a held seat. The ticket book refuses a second ticket for a seat, and counts it. */
  private sell(seat: number, buyer: number, key: string): boolean {
    if (this.ticketBySeat[seat] !== -1) {
      this.secondTicketsRefused++;
      return false;
    }
    if (this.seatStatus[seat] !== HELD || this.seatBy[seat] !== buyer) {
      // The hold was lost before the payment finished: refund (D20).
      const charge = this.charges.get(key);
      if (charge) charge.refunded = true;
      return false;
    }
    this.ticketBySeat[seat] = buyer;
    this.seatStatus[seat] = SOLD;
    this.sold++;
    this.seatVersion++;
    if (this.sold === this.hall.count && this.soldOutWall === null) this.soldOutWall = this.wall;
    return true;
  }

  // ---- Pretend Bank (6.4) -----------------------------------------------------------------------

  /** Takes a payment by its key: a key it has seen returns the first payment, not a new charge. */
  private bankCharge(key: string, buyer: number): { found: boolean } {
    if (this.charges.has(key)) return { found: true };
    this.charges.set(key, { buyer, key, refunded: false });
    return { found: false };
  }

  // ---- The visitor ------------------------------------------------------------------------------

  private admitVisitor(t: number): void {
    const v = this.visitor;
    v.admittedAt = t;
    v.stage = "turn";
    v.turnEndsAt = t + this.settings.timers.turnMs;
    this.speed = 1;
  }

  /** Skip the wait: fast-forwards the show until the visitor's turn. The order doesn't change. */
  skip(): void {
    if (this.visitor.stage !== "queued") return;
    this.speed = this.settings.queue.fastForwardSpeed;
    this.visitor.skipped = true;
  }

  /** The best free seat, or 0. */
  bestFree(): number {
    for (const id of this.hall.bestFirst) if (this.seatStatus[id] === FREE) return id;
    return 0;
  }

  /**
   * Takes the seat the page suggested. If a bot got there first, the visitor gets the next best in the
   * same request, as the engine does.
   */
  takeSuggested(wanted: number): number {
    const v = this.visitor;
    if (v.stage !== "turn") return 0;
    const got = this.seatStatus[wanted] === FREE ? wanted : this.bestFree();
    if (got === 0) return 0;
    v.fellBack = got === wanted ? null : { wanted, got };
    this.visitorHolds(got);
    return got;
  }

  /** Takes a seat picked on the map; refused if it isn't free any more. */
  takeSeat(seat: number): boolean {
    const v = this.visitor;
    if (v.stage !== "turn" || this.seatStatus[seat] !== FREE) return false;
    v.fellBack = null;
    this.visitorHolds(seat);
    return true;
  }

  private visitorHolds(seat: number): void {
    const v = this.visitor;
    v.turnLeftAtHold = v.turnEndsAt - this.now;
    this.hold(seat, VISITOR);
    this.choosing--;
    v.seat = seat;
    v.holdEndsAt = this.seatUntil[seat]!;
    v.stage = "held";
    v.botTries = [];
  }

  /** Pick a different seat: the hold goes back on sale and the turn carries on. */
  releaseHold(): void {
    const v = this.visitor;
    if (v.stage !== "held") return;
    this.release(v.seat);
    v.seat = 0;
    this.choosing++;
    v.stage = "turn";
    v.turnEndsAt = this.now + v.turnLeftAtHold;
  }

  /** More time: 2:00 more on the turn or the hold, up to 10 times each. */
  moreTime(): boolean {
    const v = this.visitor;
    const t = this.settings.timers;
    if (v.stage === "turn" && v.turnExtensions < t.extensions) {
      v.turnExtensions++;
      v.turnEndsAt += t.turnMs;
      return true;
    }
    if (isHolding(v.stage) && v.holdExtensions < t.extensions) {
      v.holdExtensions++;
      v.holdEndsAt += t.holdMs;
      this.seatUntil[v.seat] = v.holdEndsAt;
      return true;
    }
    return false;
  }

  /** Pay: the first payment is staged to time out, as on the server. */
  pay(): void {
    const v = this.visitor;
    if (v.stage !== "held") return;
    const p = this.settings.payments;
    const bank = this.settings.bank;
    v.stage = "paying";
    v.payKey = `visitor-${this.seed}`;
    v.payStartedAt = this.now;
    const key = v.payKey;
    // The bank takes the money, then holds back its answer until after the server has stopped waiting.
    this.events.push(this.now + BANK_ANSWER_MS, () => this.bankCharge(key, VISITOR));
    this.events.push(this.now + p.readTimeoutMs, () => {
      if (v.stage === "paying") v.stage = "timedOut";
    });
    // Its message about the late payment comes 10 s after the late answer.
    this.events.push(this.now + bank.lateAnswerMs + bank.firstCallbackAfterLateMs, () => {
      if (v.stage === "timedOut") this.settleVisitor("callback", true);
    });
  }

  /** Try again: the same key, so the bank returns the first payment instead of charging again. */
  tryAgain(): void {
    const v = this.visitor;
    if (v.stage !== "timedOut" || v.payKey === null) return;
    v.stage = "checking";
    v.triedAgain = true;
    this.paymentsRetried++;
    const key = v.payKey;
    this.events.push(this.now + BANK_CHECK_MS, () => {
      if (v.stage !== "checking") return;
      const { found } = this.bankCharge(key, VISITOR);
      this.settleVisitor("retry", found);
    });
  }

  /** One step for every way a payment can finish; a second one finds it done. */
  private settleVisitor(by: SettledBy, found: boolean): void {
    const v = this.visitor;
    if (v.stage === "paid" || v.payKey === null) return;
    if (!this.sell(v.seat, VISITOR, v.payKey)) return;
    v.stage = "paid";
    v.settledBy = by;
    v.retryFoundCharge = found;
    const code = Array.from({ length: 3 }, () => CODE_LETTERS[Math.floor(this.codes() * CODE_LETTERS.length)]).join("");
    v.ticket = { seat: v.seat, code: `${code}-${label(this.hall, v.seat)}`, boughtAt: new Date() };
  }

  private checkVisitorTimers(t: number): void {
    const v = this.visitor;
    if (v.stage === "turn" && t >= v.turnEndsAt) {
      v.stage = "turnLost";
      this.choosing--;
    } else if (isHolding(v.stage) && t >= v.holdEndsAt) {
      // The hold ran out: the seat goes back on sale; money already taken is refunded (D20).
      const paid = v.stage !== "held" && v.payKey !== null && this.charges.has(v.payKey);
      this.release(v.seat);
      if (paid) {
        this.charges.get(v.payKey!)!.refunded = true;
        v.refunded = true;
      }
      v.stage = "holdLost";
    }
  }

  // ---- The end of the show (6.6) ----------------------------------------------------------------

  private checkEnd(): void {
    const v = this.visitor;
    if (!this.botsStopped && this.doorsOpen) {
      const outOfTime = this.wall - this.doorsOpenWall >= this.settings.bots.stopAfterWallMs;
      if (this.sold === this.hall.count || outOfTime) {
        this.botsStopped = true;
        if (this.soldOutWall === null) this.soldOutWall = this.wall;
      }
    }
    if ((v.stage === "queued" || v.stage === "turn") && this.sold === this.hall.count) {
      if (v.stage === "turn") this.choosing--;
      v.stage = "soldOut";
      this.speed = 1;
    }
    const visitorDone = DONE.has(v.stage);
    if (this.result === null && this.botsStopped && this.payingBots === 0 && visitorDone) {
      this.result = this.check();
    }
  }

  /** The end-of-show check: recomputed from the seat records, the tickets and the bank's charges. */
  check(): ShowResult {
    let seatLedgerMismatches = 0;
    const ticketsByBuyer = new Map<number, number>();
    for (let id = 1; id <= this.hall.count; id++) {
      const owner = this.ticketBySeat[id]!;
      const sold = this.seatStatus[id] === SOLD;
      if (sold !== owner >= 0 || (sold && this.seatBy[id] !== owner)) seatLedgerMismatches++;
      if (owner >= 0) ticketsByBuyer.set(owner, (ticketsByBuyer.get(owner) ?? 0) + 1);
    }
    const chargesByBuyer = new Map<number, number>();
    let chargesWithoutTicketOrRefund = 0;
    for (const c of this.charges.values()) {
      if (!c.refunded) chargesByBuyer.set(c.buyer, (chargesByBuyer.get(c.buyer) ?? 0) + 1);
      if (!c.refunded && !ticketsByBuyer.has(c.buyer)) chargesWithoutTicketOrRefund++;
    }
    let chargedTwice = 0;
    for (const n of chargesByBuyer.values()) if (n >= 2) chargedTwice++;
    let ticketsWithoutOneCharge = 0;
    for (const [buyer, n] of ticketsByBuyer) if ((chargesByBuyer.get(buyer) ?? 0) !== n) ticketsWithoutOneCharge++;
    let outOfOrderAdmissions = 0;
    for (let i = 1; i < this.head; i++) {
      if (this.placeOf[this.queue[i]!]! < this.placeOf[this.queue[i - 1]!]!) outOfOrderAdmissions++;
    }
    const v = this.visitor;
    const doors = this.settings.queue.doorsOpenAtMs;
    return {
      seats: this.hall.count,
      sold: this.sold,
      soldOut: this.sold === this.hall.count,
      durationWallMs: (this.soldOutWall ?? this.wall) - this.doorsOpenWall,
      fastForwarded: v.skipped,
      secondTicketsRefused: this.secondTicketsRefused,
      seatLedgerMismatches,
      chargedTwice,
      chargesWithoutTicketOrRefund,
      ticketsWithoutOneCharge,
      outOfOrderAdmissions,
      triedTakenSeats: this.triedTakenSeats,
      paymentsRetried: this.paymentsRetried,
      yourWait:
        v.admittedAt === null
          ? null
          : { estimateMs: v.firstEstimateMs, actualMs: v.admittedAt - doors, skipped: v.skipped },
    };
  }

  // ---- Reading the show -------------------------------------------------------------------------

  isFree(seat: number): boolean {
    return this.seatStatus[seat] === FREE;
  }

  isYours(seat: number): boolean {
    return this.seatStatus[seat] !== FREE && this.seatBy[seat] === VISITOR;
  }

  freeInBlock(block: number): number {
    let n = 0;
    for (let id = 1; id <= this.hall.count; id++) if (this.seatStatus[id] === FREE && blockOf(this.hall, id) === block) n++;
    return n;
  }

  // ---- Test hooks (the page exposes them only with ?test in the address) -------------------------

  /** Ends the visitor's turn or hold now, as running out of time would. */
  runOutOfTime(): void {
    const v = this.visitor;
    if (v.stage === "turn") v.turnEndsAt = this.now;
    if (isHolding(v.stage)) v.holdEndsAt = this.now;
  }

  /** Sells every free seat to stand-in buyers, through the same bank and ticket book. */
  sellOut(): void {
    for (const id of this.hall.bestFirst) {
      if (this.seatStatus[id] !== FREE) continue;
      const buyer = 100000 + id;
      this.hold(id, buyer);
      this.bankCharge(`test-${id}`, buyer);
      this.sell(id, buyer, `test-${id}`);
    }
  }
}

export function isHolding(stage: Stage): boolean {
  return stage === "held" || stage === "paying" || stage === "timedOut" || stage === "checking";
}
