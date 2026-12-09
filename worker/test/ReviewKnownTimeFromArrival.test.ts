// Review of M6 and M4 after their clean-up round (verify-cleanup, 2026-12-07), at c15e4b9. One claim of the fix for M6's
// fifth review, problem 2, that does not hold in two corners.
//
// TASKS.md (Status, 2026-12-06, and "Fifth review of M6", fix 2): "The day's refusal says 00:00 UTC only once the show
// time that no report can take back uses up the 30 minutes: the shows that ended, and each open show up to the latest
// moment the object knows it ran (its `201`'s arrival, or the asking of a report that listed it running)";
// ARCHITECTURE.md Section 9 ("the engine answered that report later, so whatever end a later report gives the show is
// no earlier"); host-store.ts, `visitorKnownShowMsToday`: "The part of `visitorShowMsToday` that no later report can
// take back". The fix moved a running show's `seen_ms` from its report's arrival to its asking, since an answer can
// reach the object seconds after the engine made it (its own test: asked at T0 + 64 s, arriving at T0 + 70 s). Two
// times on the ended path still come from the answer's arrival (`now` in `applyReportedShows`):
//
// 1. An ended show's end, `now - endedForMs`: late by the time the answer took to arrive. The next report, answered
//    sooner, moves `ended_ms` earlier (the `known.ended_ms > endedMs` branch), and so takes back known show time.
// 2. The `seen_ms` of a show the object first learns from the ended list (a Join whose answer was lost): the answer's
//    arrival, after the show's end. A report asked before that end and answered after it (a stats refresh of the
//    engineer view, while the alarm reads its own) lists the show running: `ON CONFLICT ... SET seen_ms = MAX(...),
//    ended_ms = NULL` re-opens it with that arrival as the latest moment it is known to run.
//
// In both, a visitor whose true show time today is under 30 minutes is told 00:00 UTC (Retry-After about 57,500 s),
// and the refusal ends at the next report, a minute later: the symptom of the fifth review's problem 2, in a corner
// it does not cover. All 4 tests fail on c15e4b9.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { HostStore } from "../src/host-store";
import {
  MINUTE, SECOND, T0, VISITOR_A, holdPort, hostHarness, isEngineReport, setNow, type HostHarness,
} from "./support/fakes";
import { sqlStorage } from "./support/sql";

beforeEach(() => {
  vi.useFakeTimers({ toFake: ["Date"] });
  setNow(T0);
  for (const level of ["log", "warn", "error"] as const) vi.spyOn(console, level).mockImplementation(() => undefined);
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.useRealTimers();
});

async function bodyOf(response: Response): Promise<Record<string, unknown>> {
  return (await response.json()) as Record<string, unknown>;
}

/** POST /shows until the engine is ready and makes the show (the game's retry on engine_waking). */
async function startShow(h: HostHarness, key: string = crypto.randomUUID()): Promise<string> {
  let answer = await h.request("POST", "/api/v1/shows", { key });
  for (let tries = 0; answer.status === 503 && tries < 60; tries++) {
    await h.advanceTo(Date.now() + 2 * SECOND);
    answer = await h.request("POST", "/api/v1/shows", { key });
  }
  expect(answer.status).toBe(201);
  return String((await bodyOf(answer)).showId);
}

/** A's shows today from an earlier wake: one show of `ms`, from 07:20 UTC. */
function earlierShows(h: HostHarness, ms: number): void {
  h.storage.sql.rows("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
    "earlier", VISITOR_A, T0 - 40 * MINUTE, T0 - 40 * MINUTE + ms, T0 - 40 * MINUTE + ms);
}

/** The connection breaks after the engine answered the first Join with `key` (as in engine-host.test.ts). */
function breakJoinAfterEngine(h: HostHarness, key: string): void {
  const original = h.container.getTcpPort.bind(h.container);
  let used = false;
  h.container.getTcpPort = (port: number) => {
    const inner = original(port);
    if (port !== 8080) return inner;
    return {
      fetch: async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
        const request = new Request(input, init);
        if (used || request.method !== "POST" || request.headers.get("idempotency-key") !== key) return inner.fetch(request);
        used = true;
        const answer = await inner.fetch(request);
        await answer.body?.cancel();
        throw new TypeError("connection reset after the engine answered (test)");
      },
    };
  };
}

/** A day's refusal as the visitor gets it, and whether it says a minute at most (by `latest`). */
async function dayRefusal(answer: Response, latest: number): Promise<Record<string, unknown>> {
  const body = await bodyOf(answer);
  const header = answer.headers.get("retry-after");
  const reopensAt = String(body.reopensAt);
  return { status: answer.status, code: body.code, header, reopensAt,
    withinAMinute: Number(header) <= 60 && Date.parse(reopensAt) <= latest };
}

const known = (store: HostStore, at: number): number => store.visitorKnownShowMsToday(VISITOR_A, at);

describe("review of M6 and M4 after their clean-up round: known show time taken from an answer's arrival", () => {
  it("tells a visitor 00:00 UTC for a show whose end came in a slow answer, though the next report lets them through", async () => {
    // 29 min 0 s of A's shows today; A's show made and counted at T0 + 4 s. A finishes it at T0 + 60 s (D21): the
    // engine ends it then.
    const h = await hostHarness();
    earlierShows(h, 29 * MINUTE);
    const showId = await startShow(h);
    expect(Date.now()).toBe(T0 + 4 * SECOND);
    setNow(T0 + 60 * SECOND);
    expect((await h.request("POST", `/api/v1/shows/${showId}/leave`)).status).toBe(200);
    await h.advanceTo(T0 + 63 * SECOND);
    expect(h.storage.alarmAt).toBe(T0 + 64 * SECOND);
    // The alarm asks for its report at T0 + 64 s and the engine answers at once: the show ended 4 s ago, after 56 s.
    // The answer reaches the object at T0 + 68.5 s (the builder's own test of fix 2 has one arrive 6 s after its asking),
    // so the object ends the show at T0 + 64.5 s.
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    setNow(T0 + 64 * SECOND);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    setNow(T0 + 68.5 * SECOND);
    report.release();
    await alarm;
    // At T0 + 70 s A taps Play again. True show time today: 29 min 56 s. Counted and "known": 30 min 0.5 s.
    setNow(T0 + 70 * SECOND);
    const refused = await dayRefusal(await h.request("POST", "/api/v1/shows", { key: "again-1" }), T0 + 130 * SECOND);
    // The alarm's next report (T0 + 128.5 s), answered at once, gives the show's end as T0 + 60 s: 29 min 56 s, and A
    // plays at T0 + 130 s. The refusal ended 58.5 s after it was given; on c15e4b9 it said Retry-After 57530 and
    // reopensAt 00:00 UTC.
    await h.advanceTo(T0 + 130 * SECOND);
    const again = (await h.request("POST", "/api/v1/shows", { key: "again-2" })).status;
    expect({ refused, again }).toEqual({
      refused: expect.objectContaining({ status: 429, code: "visitor_daily_limit", withinAMinute: true }), again: 201,
    });
  });

  it("tells a visitor 00:00 UTC for a lost Join's show that a stale stats report re-opened, though the next report lets them through", async () => {
    // 29 min 2 s of A's shows today. A's Join wakes the engine; when it is ready (T0 + 4 s) the engine makes show X and
    // the connection breaks before its answer reaches the object: X is never counted, and the Join counts as lost.
    const h = await hostHarness();
    earlierShows(h, 29 * MINUTE + 2 * SECOND);
    breakJoinAfterEngine(h, "lost");
    let lost = await h.request("POST", "/api/v1/shows", { key: "lost" });
    for (let tries = 0; lost.status === 503 && tries < 10; tries++) {
      await h.advanceTo(Date.now() + 2 * SECOND);
      lost = await h.request("POST", "/api/v1/shows", { key: "lost" });
    }
    expect({ status: lost.status, at: Date.now() - T0, made: h.engine.shows.size }).toEqual({ status: 500, at: 4000, made: 1 });
    const showX = [...h.engine.shows.keys()][0] ?? "";
    expect(h.storage.alarmAt).toBe(T0 + 64 * SECOND);
    // At T0 + 59 s the engineer view asks for stats: the object asks for a report, which the engine answers at once with
    // X running (55 s). That answer reaches the object at T0 + 64.5 s, after the alarm's own report.
    setNow(T0 + 59 * SECOND);
    const stale = holdPort(h, 8081, isEngineReport, "answer-first");
    const stats = h.request("GET", "/api/v1/engine/stats");
    await stale.reached;
    // X plays out at T0 + 59.2 s (its visitor never got its id).
    h.engine.endShow(showX, T0 + 59.2 * SECOND);
    // The alarm's report (T0 + 64 s) lists X among the ended shows: the object adds it, 55.2 s, with seen_ms T0 + 64 s.
    await h.advanceTo(T0 + 64 * SECOND);
    // The stale answer (asked at T0 + 59 s) lists X running: re-opened, known to run until T0 + 64 s.
    setNow(T0 + 64.5 * SECOND);
    stale.release();
    expect((await stats).status).toBe(200);
    // At T0 + 65 s A taps Play. True show time today: 29 min 57.2 s; by the rule (X known to run until the asking of the
    // report that listed it running, T0 + 59 s): 29 min 57 s. On c15e4b9 "known": 30 min 2 s.
    setNow(T0 + 65 * SECOND);
    const refused = await dayRefusal(await h.request("POST", "/api/v1/shows", { key: "again-1" }), T0 + 125 * SECOND);
    // The alarm's next report (T0 + 124 s) ends X at T0 + 59.2 s again, and A plays at T0 + 125 s. On c15e4b9 the
    // refusal said Retry-After 57535 and reopensAt 00:00 UTC.
    await h.advanceTo(T0 + 125 * SECOND);
    const again = (await h.request("POST", "/api/v1/shows", { key: "again-2" })).status;
    expect({ refused, again }).toEqual({
      refused: expect.objectContaining({ status: 429, code: "visitor_daily_limit", withinAMinute: true }), again: 201,
    });
  });

  it("never lets a later report take back an ended show's known time (its end from a slow answer)", () => {
    const store = new HostStore(sqlStorage() as unknown as SqlStorage);
    store.migrate();
    store.countShow("show-1", VISITOR_A, T0 + 4 * SECOND);
    // Asked at T0 + 64 s, answered at once (ended 4 s ago, after 56 s), arriving at T0 + 68.5 s.
    store.applyReportedShows([], [{ showId: "show-1", visitor: VISITOR_A, ranForMs: 56 * SECOND, endedForMs: 4 * SECOND }],
      T0 + 68.5 * SECOND, T0 + 64 * SECOND);
    const first = known(store, T0 + 70 * SECOND);
    // The next report, asked and answered at T0 + 128.5 s.
    store.applyReportedShows([], [{ showId: "show-1", visitor: VISITOR_A, ranForMs: 56 * SECOND, endedForMs: 68.5 * SECOND }],
      T0 + 128.5 * SECOND, T0 + 128.5 * SECOND);
    const later = known(store, T0 + 130 * SECOND);
    // On c15e4b9: first 60500 (to the answer's arrival less endedForMs), later 56000: 4.5 s taken back.
    expect({ first, later, takenBack: first > later }, `known ${first} ms, then ${later} ms`)
      .toEqual({ first: expect.any(Number), later: 56 * SECOND, takenBack: false });
  });

  it("never lets a later report take back a re-opened show's known time (seen when the ended list arrived)", () => {
    const store = new HostStore(sqlStorage() as unknown as SqlStorage);
    store.migrate();
    // The alarm's report, asked and answered at T0 + 64 s: a show the object never counted, ended 4.8 s ago after 55.2 s.
    store.applyReportedShows([], [{ showId: "x", visitor: VISITOR_A, ranForMs: 55.2 * SECOND, endedForMs: 4.8 * SECOND }],
      T0 + 64 * SECOND, T0 + 64 * SECOND);
    // A stats report asked at T0 + 59 s (X running for 55 s), answered after it, at T0 + 64.5 s.
    store.applyReportedShows([{ showId: "x", visitor: VISITOR_A, runningForMs: 55 * SECOND }], [],
      T0 + 64.5 * SECOND, T0 + 59 * SECOND);
    const reopened = known(store, T0 + 65 * SECOND);
    // The next report, asked and answered at T0 + 124 s, gives the end again.
    store.applyReportedShows([], [{ showId: "x", visitor: VISITOR_A, ranForMs: 55.2 * SECOND, endedForMs: 64.8 * SECOND }],
      T0 + 124 * SECOND, T0 + 124 * SECOND);
    const later = known(store, T0 + 125 * SECOND);
    // On c15e4b9: reopened 60000 (seen at the first answer's arrival, T0 + 64 s), later 55200: 4.8 s taken back.
    expect({ reopened, later, takenBack: reopened > later }, `known ${reopened} ms, then ${later} ms`)
      .toEqual({ reopened: expect.any(Number), later: 55.2 * SECOND, takenBack: false });
  });
});
