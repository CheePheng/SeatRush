// The game: one obvious action per screen. The show runs in this page (src/model/show.ts); the page
// moves its clock on each animation frame, but not while the page is hidden, so a locked phone or
// another app pauses the whole show. No storage, cookies or network: a reload starts a new show.

import { useEffect, useLayoutEffect, useRef, useState } from "preact/hooks";
import { blockName, blockOf, numberOf, rowLetter } from "../model/hall";
import { Show, isHolding } from "../model/show";
import { SETTINGS } from "../settings";
import { COPY } from "../copy";
import { HallMap } from "./HallMap";
import { Crowd } from "./Crowd";
import { SeatGrid } from "./SeatGrid";
import { Panel } from "./Panel";

const RENDER_EVERY_MS = 100;
const DOORS_BANNER_MS = 2500;
const SKIP_HIDES_UNDER_MS = 3000;
const QUEUE_STATUS_EVERY_MS = 10_000;

export interface Options {
  seed?: number;
  test: boolean;
}

type Screen =
  | "first"
  | "waiting"
  | "queued"
  | "turn"
  | "held"
  | "paying"
  | "timedOut"
  | "checking"
  | "paid"
  | "ticket"
  | "turnLost"
  | "holdLost"
  | "soldOut";

function newSeed(): number {
  const a = new Uint32Array(1);
  crypto.getRandomValues(a);
  return a[0]! % 1_000_000;
}

function clock(ms: number): string {
  const s = Math.max(0, Math.ceil(ms / 1000));
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`;
}

function seatWords(show: Show, seat: number): { row: string; number: number; text: string } {
  const row = rowLetter(show.hall, seat);
  const number = numberOf(show.hall, seat);
  return { row, number, text: `row ${row}, seat ${number}` };
}

function useReducedMotion(): boolean {
  const query = typeof matchMedia === "function" ? matchMedia("(prefers-reduced-motion: reduce)") : null;
  const [reduced, setReduced] = useState(query?.matches ?? false);
  useEffect(() => {
    if (!query) return;
    const on = () => setReduced(query.matches);
    query.addEventListener("change", on);
    return () => query.removeEventListener("change", on);
  }, []);
  return reduced;
}

export function App({ options }: { options: Options }) {
  const [show, setShow] = useState<Show | null>(null);
  const [, setFrame] = useState(0);
  const [ticketShown, setTicketShown] = useState(false);
  const [panelOpen, setPanelOpen] = useState(() => /^#(engineers|how-it-works)$/.test(location.hash));
  const [block, setBlock] = useState<number | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [status, setStatus] = useState("");
  const reduced = useReducedMotion();
  const heading = useRef<HTMLHeadingElement>(null);
  const skipButton = useRef<HTMLButtonElement>(null);
  const lastQueueStatus = useRef(-Infinity);
  const howButton = useRef<HTMLButtonElement>(null);

  // ---- The clock: advance the show each frame while the page is visible --------------------------
  useEffect(() => {
    if (!show) return;
    let last = performance.now();
    let lastRender = 0;
    let lastStage = show.visitor.stage;
    let raf = 0;
    const frame = (now: number) => {
      const dt = Math.min(now - last, 100);
      last = now;
      if (!document.hidden) show.advance(dt);
      // Redraw about 10 times a second, and at once when the visitor's step changes (their own
      // actions included), so a press is answered on the next frame.
      if (now - lastRender >= RENDER_EVERY_MS || show.visitor.stage !== lastStage) {
        lastStage = show.visitor.stage;
        lastRender = now;
        setFrame((f) => f + 1);
      }
      raf = requestAnimationFrame(frame);
    };
    // Whatever time passed while hidden is never handed to the show.
    const onVisibility = () => {
      last = performance.now();
    };
    document.addEventListener("visibilitychange", onVisibility);
    raf = requestAnimationFrame(frame);
    return () => {
      cancelAnimationFrame(raf);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [show]);

  // ---- Test hooks, only with ?test in the address ------------------------------------------------
  useEffect(() => {
    if (!options.test) return;
    (window as unknown as { seatRush: unknown }).seatRush = {
      show: () => show,
      runOutOfTime: () => show?.runOutOfTime(),
      sellOut: () => show?.sellOut(),
      skipTime: (ms: number) => show?.advance(ms),
    };
  }, [show]);

  const start = () => {
    setTicketShown(false);
    setBlock(null);
    setNotice(null);
    lastQueueStatus.current = -Infinity;
    setShow(new Show(SETTINGS, options.seed ?? newSeed()));
  };

  const v = show?.visitor;
  let screen: Screen = "first";
  if (show && v) screen = v.stage === "paid" && ticketShown ? "ticket" : v.stage;

  // ---- Skip: if it has focus as it hides, focus goes to the queue heading first -------------------
  const estimate = show && screen === "queued" ? show.estimate() : null;
  const fastForwarding = !!show && show.speed > 1;
  const skipVisible =
    screen === "queued" && !fastForwarding && show!.ahead() > 0 && estimate !== null && (estimate.ms === null || estimate.ms >= SKIP_HIDES_UNDER_MS);
  if (!skipVisible && skipButton.current && document.activeElement === skipButton.current) {
    heading.current?.focus({ preventScroll: true });
  }

  // ---- Focus and titles when the screen changes ------------------------------------------------
  const prevScreen = useRef<Screen>("first");
  useLayoutEffect(() => {
    if (prevScreen.current === screen) return;
    prevScreen.current = screen;
    setBlock(null);
    const t = COPY.titles;
    const titles: Partial<Record<Screen, string>> = {
      first: t.first,
      waiting: t.waiting,
      queued: t.queued,
      turn: t.turn,
      held: t.held,
      paying: t.paying,
      timedOut: t.timedOut,
      checking: t.paying,
      paid: t.paid,
      ticket: t.ticket,
    };
    document.title = titles[screen] ?? t.over;
    // Move focus to the new heading unless the visitor is in the top bar or the panel.
    const active = document.activeElement;
    const keep = panelOpen || (active && active !== document.body && !document.querySelector("main")?.contains(active) && active.isConnected);
    if (screen !== "first" && !keep) heading.current?.focus({ preventScroll: true });
  });

  // ---- The status region: milestones, and the queue every 10 s ---------------------------------
  useEffect(() => {
    if (!show || !v) return;
    const seat = v.seat > 0 ? seatWords(show, v.seat) : null;
    const messages: Partial<Record<Screen, string>> = {
      turn: (() => {
        const best = show.bestFree();
        if (!best) return COPY.turn.heading;
        const w = seatWords(show, best);
        return COPY.sr.turn(w.row, w.number);
      })(),
      held: seat ? COPY.sr.held(seat.row, seat.number) : "",
      paid: COPY.sr.paid,
      ticket: seat ? COPY.sr.ticket(seat.row, seat.number) : "",
    };
    const m = messages[screen];
    if (m) setStatus(m);
  }, [screen]);
  useEffect(() => {
    if (screen !== "queued" || !show) return;
    const e = show.estimate();
    const s = e.ms === null ? null : e.ms / 1000;
    if (lastQueueStatus.current === -Infinity) {
      lastQueueStatus.current = show.wall;
      setStatus(COPY.sr.doors(show.visitor.place, s));
    } else if (show.wall - lastQueueStatus.current >= QUEUE_STATUS_EVERY_MS) {
      lastQueueStatus.current = show.wall;
      setStatus(show.ahead() === 0 ? COPY.queue.next : COPY.sr.queue(show.ahead(), s));
    }
  });
  // The show's result, once its check has run, for whoever is on the ticket or an end screen.
  const resultReady = !!show?.result;
  useEffect(() => {
    if (!show || !resultReady || !["ticket", "turnLost", "holdLost", "soldOut"].includes(screen)) return;
    const lines = resultLines(show);
    if (lines) setStatus(lines.join(" "));
  }, [resultReady, screen === "ticket"]);

  // Where focus was when the panel opened, taken before the page behind it goes inert (which drops
  // focus), and given back once it is live again.
  const panelReturn = useRef<HTMLElement | null>(null);
  const openPanel = () => {
    panelReturn.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    setPanelOpen(true);
  };
  const closePanel = () => {
    setPanelOpen(false);
    if (/^#(engineers|how-it-works)$/.test(location.hash)) history.replaceState(null, "", location.pathname + location.search);
  };
  useEffect(() => {
    if (panelOpen) return;
    const back = panelReturn.current;
    panelReturn.current = null;
    if (back?.isConnected) back.focus({ preventScroll: true });
    else if (back) howButton.current?.focus({ preventScroll: true });
  }, [panelOpen]);

  return (
    <div class={`app screen-${screen}`}>
      <div class="frame" inert={panelOpen}>
        <header class="bar">
          <span class="brand">{COPY.tabTitle.split(":")[0]}</span>
          <button
            ref={howButton}
            type="button"
            class="text-button how"
            aria-haspopup="dialog"
            aria-expanded={panelOpen}
            onClick={openPanel}
          >
            {COPY.howItWorks}
          </button>
        </header>
        <main>
          {screen === "first" && <First onJoin={start} />}
          {show && v && screen === "waiting" && <Waiting show={show} heading={heading} reduced={reduced} />}
          {show && v && screen === "queued" && (
            <Queue
              show={show}
              heading={heading}
              reduced={reduced}
              skipButton={skipButton}
              skipVisible={skipVisible}
              fastForwarding={fastForwarding}
            />
          )}
          {show && v && (screen === "turn" || isHolding(v.stage)) && (
            <Turn
              show={show}
              heading={heading}
              reduced={reduced}
              block={block}
              setBlock={setBlock}
              notice={notice}
              setNotice={setNotice}
            />
          )}
          {show && v && screen === "paid" && <Paid show={show} heading={heading} onTicket={() => setTicketShown(true)} />}
          {show && v && screen === "ticket" && <TicketScreen show={show} heading={heading} onAgain={start} onHow={openPanel} reduced={reduced} />}
          {show && v && (screen === "turnLost" || screen === "holdLost" || screen === "soldOut") && (
            <End show={show} screen={screen} heading={heading} onAgain={start} onHow={openPanel} />
          )}
        </main>
        <div class="sr-only" role="status" aria-live="polite">
          {status}
        </div>
      </div>
      <Panel open={panelOpen} seed={show?.seed ?? null} onClose={closePanel} />
    </div>
  );
}

// ---- Screens ---------------------------------------------------------------------------------------

type HeadingRef = { current: HTMLHeadingElement | null };

function First({ onJoin }: { onJoin: () => void }) {
  const f = COPY.first;
  const seats = SETTINGS.hall.rows * SETTINGS.hall.seatsPerRow;
  return (
    <section class="first">
      <div class="poster">
        <HallMap show={null} poster label={f.hallAlt(seats)} className="poster-full" />
        <HallMap show={null} poster band label={f.hallAlt(seats)} className="poster-band" />
      </div>
      <div class="first-text">
        <h1 class="band">{f.band}</h1>
        <p class="where">{f.where}</p>
        <p class="pitch">{f.pitch(SETTINGS.bots.count)}</p>
        <div class="action">
          <button type="button" class="primary" onClick={onJoin}>
            {f.join}
          </button>
          <p class="small">{f.small}</p>
        </div>
      </div>
    </section>
  );
}

function Waiting({ show, heading, reduced }: { show: Show; heading: HeadingRef; reduced: boolean }) {
  const left = Math.max(1, Math.ceil((show.settings.queue.doorsOpenAtMs - show.now) / 1000));
  return (
    <section class="waiting">
      <h1 ref={heading} tabIndex={-1} class="big-label">
        {COPY.waiting.title}
      </h1>
      <p class="countdown" aria-hidden="true">
        {left}
      </p>
      <p class="lead">{COPY.waiting.withYou(show.settings.bots.waitingAtDoors)}</p>
      {!reduced && <Crowd show={show} />}
    </section>
  );
}

function Queue({
  show,
  heading,
  reduced,
  skipButton,
  skipVisible,
  fastForwarding,
}: {
  show: Show;
  heading: HeadingRef;
  reduced: boolean;
  skipButton: { current: HTMLButtonElement | null };
  skipVisible: boolean;
  fastForwarding: boolean;
}) {
  const q = COPY.queue;
  const v = show.visitor;
  const ahead = show.ahead();
  const e = show.estimate();
  const justOpened = show.wall - show.doorsOpenWall < DOORS_BANNER_MS && !fastForwarding;
  let when: string;
  let basis: string | null = null;
  if (fastForwarding) when = q.skipping;
  else if (ahead === 0) when = v.place === 1 && justOpened ? q.first : q.next;
  else if (e.ms === null) when = q.none;
  else {
    when = q.turnIn(e.ms / 1000);
    basis = e.basis === "gate_rate" ? q.gateRate(show.settings.queue.gateRatePerSec) : q.measured;
  }
  return (
    <section class="queue">
      {justOpened ? (
        <div class="doors">
          <h1 ref={heading} tabIndex={-1} class="big-label">
            {COPY.waiting.open}
          </h1>
          <p class="lead strong">{COPY.waiting.number(v.place)}</p>
          <p class="note">{COPY.waiting.fair}</p>
        </div>
      ) : (
        <div class="ahead">
          <h1 ref={heading} tabIndex={-1} class="sr-only">
            {`${ahead.toLocaleString("en-GB")} ${q.ahead}`}
          </h1>
          <p class="big-number" aria-hidden="true">
            {ahead.toLocaleString("en-GB")}
          </p>
          <p class="big-caption" aria-hidden="true">
            {q.ahead}
          </p>
          <p class="lead strong">{when}</p>
          {basis && <p class="note">{basis}</p>}
          {show.likelySoldOutBeforeYou() && ahead > 0 && <p class="lead">{q.likelySoldOut}</p>}
        </div>
      )}
      {!reduced && <Crowd show={show} />}
      <p class="note">{q.behind(show.behind())}</p>
      <p class="note">{q.bots}</p>
      <div class="action">
        {skipVisible && (
          <>
            <button ref={skipButton} type="button" class="primary" onClick={() => show.skip()}>
              {q.skip}
            </button>
            <p class="small">{q.skipNote}</p>
          </>
        )}
      </div>
    </section>
  );
}

function Turn({
  show,
  heading,
  reduced,
  block,
  setBlock,
  notice,
  setNotice,
}: {
  show: Show;
  heading: HeadingRef;
  reduced: boolean;
  block: number | null;
  setBlock: (b: number | null) => void;
  notice: string | null;
  setNotice: (n: string | null) => void;
}) {
  const t = COPY.turn;
  const v = show.visitor;
  const holding = isHolding(v.stage);
  const best = show.bestFree();
  const bestWords = best ? seatWords(show, best) : null;
  const free = show.free;
  const turnLeft = v.turnEndsAt - show.now;
  const warn = v.stage === "turn" && turnLeft <= show.settings.timers.warningMs;

  const takeSuggested = () => {
    if (!best) return;
    const got = show.takeSuggested(best);
    if (got && v.fellBack) setNotice(t.fellBack(seatWords(show, v.fellBack.wanted).text, seatWords(show, got).text));
    else setNotice(null);
  };
  const pick = (seat: number) => {
    if (show.isYours(seat)) return;
    if (!show.isFree(seat)) {
      setNotice(t.justTaken);
      return;
    }
    if (!show.takeSeat(seat)) {
      const next = show.bestFree();
      setNotice(next ? t.pickedTaken(seatWords(show, seat).text, seatWords(show, next).text) : t.justTaken);
      return;
    }
    setNotice(null);
  };

  return (
    <section class={`turn ${holding ? "is-holding" : ""}`}>
      <div class="turn-head">
        {!holding && (
          <h1 ref={heading} tabIndex={-1}>
            {t.heading}
          </h1>
        )}
        <p class="seats-left">
          <span class="num">{t.left(free)}</span>
        </p>
      </div>
      <div class="map-area">
        {block === null || holding ? (
          <HallMap
            show={show}
            suggested={holding ? 0 : best}
            onBlock={holding ? undefined : (b) => setBlock(b)}
            now={show.now}
            reducedMotion={reduced}
            label={holding ? undefined : t.heading}
          />
        ) : (
          <div class="block-view">
            <button type="button" class="text-button" onClick={() => setBlock(null)}>
              {t.back}
            </button>
            <h2 class="block-title">{t.block(blockName(block), show.freeInBlock(block))}</h2>
            <SeatGrid show={show} block={block} label={blockName(block)} onPick={pick} />
          </div>
        )}
        {!holding && (
          <p class="legend" aria-hidden="true">
            <span class="key free" /> {t.free} <span class="key taken" /> {t.taken} <span class="key yours" /> {t.yours}
          </p>
        )}
      </div>
      {!holding && (
        <div class="action">
          {notice && (
            <p class="notice" role="status">
              {notice}
            </p>
          )}
          {warn && <Warning text={t.warning(clock(turnLeft))} onMore={() => show.moreTime()} canMore={v.turnExtensions < show.settings.timers.extensions} />}
          {bestWords ? (
            <>
              <button type="button" class="primary" onClick={takeSuggested}>
                {t.take(bestWords.row, bestWords.number)}
              </button>
              <p class="small">{t.takeNote}</p>
            </>
          ) : (
            <p class="lead">{t.noneFree}</p>
          )}
        </div>
      )}
      {holding && <HoldSheet show={show} heading={heading} notice={notice} setNotice={setNotice} />}
    </section>
  );
}

function Warning({ text, onMore, canMore }: { text: string; onMore: () => void; canMore: boolean }) {
  // Announced once as it appears; the countdown beside it is not read out every second.
  const [first] = useState(text);
  return (
    <div class="warning">
      <p role="alert" class="sr-only">
        {first}
      </p>
      <p aria-hidden="true">{text}</p>
      {canMore && (
        <button type="button" class="secondary" onClick={onMore}>
          {COPY.turn.moreTime}
        </button>
      )}
    </div>
  );
}

function HoldSheet({ show, heading, notice, setNotice }: { show: Show; heading: HeadingRef; notice: string | null; setNotice: (n: string | null) => void }) {
  const h = COPY.held;
  const p = COPY.paying;
  const v = show.visitor;
  const seat = seatWords(show, v.seat);
  const left = v.holdEndsAt - show.now;
  const warn = left <= show.settings.timers.warningMs;
  const more = <Warning text={h.warning(clock(left))} onMore={() => show.moreTime()} canMore={v.holdExtensions < show.settings.timers.extensions} />;

  if (v.stage === "paying" || v.stage === "checking") {
    return (
      <div class="sheet">
        <h1 ref={heading} tabIndex={-1} class="sheet-title">
          {v.stage === "paying" ? p.asking : p.checking}
        </h1>
        <p class="lead">{`Row ${seat.row}, seat ${seat.number}`}</p>
        <p class="note">{h.heldFor(clock(left))}</p>
      </div>
    );
  }
  if (v.stage === "timedOut") {
    return (
      <div class="sheet">
        <h1 ref={heading} tabIndex={-1} class="sheet-title">
          {p.timedOut}
        </h1>
        <p class="lead">{p.noAnswer}</p>
        <p class="lead strong">{p.stillHeld(clock(left))}</p>
        <p class="note">{p.botsTried(v.botTries.length)}</p>
        {warn && more}
        <button type="button" class="primary" onClick={() => show.tryAgain()}>
          {p.tryAgain}
        </button>
        <p class="small">{p.staged}</p>
      </div>
    );
  }
  return (
    <div class="sheet">
      {notice && (
        <p class="notice" role="status">
          {notice}
        </p>
      )}
      <h1 ref={heading} tabIndex={-1} class="sheet-title">
        {`Row ${seat.row}, seat ${seat.number}`}
      </h1>
      <p class="lead">
        {blockName(blockOf(show.hall, v.seat))}. {h.price}
      </p>
      <p class="lead strong">{h.heldFor(clock(left))}</p>
      {warn && more}
      <button
        type="button"
        class="primary"
        onClick={() => {
          setNotice(null);
          show.pay();
        }}
      >
        {h.pay}
      </button>
      <p class="small">{h.pretend}</p>
      <button
        type="button"
        class="text-button"
        onClick={() => {
          setNotice(null);
          show.releaseHold();
        }}
      >
        {h.different}
      </button>
    </div>
  );
}

function Paid({ show, heading, onTicket }: { show: Show; heading: HeadingRef; onTicket: () => void }) {
  const p = COPY.paying;
  const v = show.visitor;
  const how =
    v.settledBy === "callback"
      ? p.byCallback
      : v.retryFoundCharge
        ? p.byRetry
        : p.byRetryNew;
  return (
    <section class="paid">
      <h1 ref={heading} tabIndex={-1} class="big-label">
        {p.paid}
      </h1>
      <p class="lead strong">{p.once}</p>
      <p class="lead">{how}</p>
      <p class="note">{p.triedWhilePaying(v.botTries.length)}</p>
      <div class="action">
        <button type="button" class="primary" onClick={onTicket}>
          {p.getTicket}
        </button>
      </div>
    </section>
  );
}

function TicketScreen({ show, heading, onAgain, onHow, reduced }: { show: Show; heading: HeadingRef; onAgain: () => void; onHow: () => void; reduced: boolean }) {
  const k = COPY.ticket;
  const v = show.visitor;
  const t = v.ticket!;
  const seat = seatWords(show, t.seat);
  const date = t.boughtAt.toLocaleDateString("en-GB", { weekday: "short", day: "numeric", month: "short", year: "numeric" }).replace(/,/g, "");
  const time = t.boughtAt.toLocaleTimeString("en-GB", { hour: "2-digit", minute: "2-digit" });
  return (
    <section class="ticket-screen">
      <h1 ref={heading} tabIndex={-1} class="sr-only">
        {k.heading}
      </h1>
      <div class={`ticket ${reduced ? "" : "feed"}`}>
        <div class="ticket-main">
          <p class="t-band">{k.band}</p>
          <p class="t-hall">{k.hall}</p>
          <p class="t-when">{k.when(date)}</p>
          <dl class="t-seat">
            <div>
              <dt>{k.row}</dt>
              <dd>{seat.row}</dd>
            </div>
            <div>
              <dt>{k.seat}</dt>
              <dd>{seat.number}</dd>
            </div>
            <div class="t-block">
              <dt class="sr-only">Block</dt>
              <dd>{blockName(blockOf(show.hall, t.seat))}</dd>
            </div>
          </dl>
          <p class="t-admit">{k.admit}</p>
          <p class="stamp">{k.stamp}</p>
          <p class="t-code">
            {k.code(t.code)}
            <br />
            {k.bought(time)}
          </p>
        </div>
        <Stub show={show} />
      </div>
      <div class="action">
        <button type="button" class="primary" onClick={onAgain}>
          {COPY.result.playAgain}
        </button>
        <button type="button" class="text-button" onClick={onHow}>
          {COPY.result.seeHow}
        </button>
      </div>
    </section>
  );
}

function Stub({ show }: { show: Show }) {
  const lines = resultLines(show);
  if (!lines) {
    return (
      <div class="stub">
        <p>{COPY.result.selling(show.hall.count - show.sold)}</p>
      </div>
    );
  }
  return (
    <div class="stub">
      {lines.map((line) => (
        <p key={line}>{line}</p>
      ))}
    </div>
  );
}

/** The stub's lines once the end-of-show check has run, or null before. */
function resultLines(show: Show): string[] | null {
  const r = COPY.result;
  const result = show.result;
  if (!result) return null;
  const lines: string[] = [];
  const s = result.durationWallMs / 1000;
  if (!result.soldOut) lines.push(r.soldOf(result.sold, result.seats));
  else lines.push(result.fastForwarded ? r.soldInSkipped(result.seats, s) : r.soldIn(result.seats, s));
  if (result.secondTicketsRefused === 0 && result.seatLedgerMismatches === 0) lines.push(r.noneTwice);
  if (result.secondTicketsRefused > 0) lines.push(r.refused(result.secondTicketsRefused));
  if (result.seatLedgerMismatches > 0) lines.push(r.mismatch(result.seatLedgerMismatches));
  if (result.chargedTwice > 0) lines.push(r.chargedTwice(result.chargedTwice));
  if (result.chargesWithoutTicketOrRefund > 0) lines.push(r.orphanCharges(result.chargesWithoutTicketOrRefund));
  if (result.ticketsWithoutOneCharge > 0) lines.push(r.oddTickets(result.ticketsWithoutOneCharge));
  const w = result.yourWait;
  if (w) {
    if (w.actualMs === 0) lines.push(r.noWait);
    else if (w.estimateMs === null) lines.push(r.noEstimate);
    else lines.push(w.skipped ? r.waitSkipped(w.estimateMs, w.actualMs) : r.wait(w.estimateMs, w.actualMs));
  }
  return lines;
}

function End({ show, screen, heading, onAgain, onHow }: { show: Show; screen: Screen; heading: HeadingRef; onAgain: () => void; onHow: () => void }) {
  const e = COPY.ends;
  const v = show.visitor;
  const text =
    screen === "soldOut"
      ? v.admittedAt === null
        ? e.soldOut
        : e.soldOutTurn
      : screen === "turnLost"
        ? e.turnLost
        : v.refunded
          ? e.holdLostRefunded
          : e.holdLost;
  return (
    <section class="end">
      <h1 ref={heading} tabIndex={-1} class="end-title">
        {text}
      </h1>
      <div class="ticket plain">
        <Stub show={show} />
      </div>
      <div class="action">
        <button type="button" class="primary" onClick={onAgain}>
          {COPY.result.playAgain}
        </button>
        <button type="button" class="text-button" onClick={onHow}>
          {COPY.result.seeHow}
        </button>
      </div>
    </section>
  );
}
