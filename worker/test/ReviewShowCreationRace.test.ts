// Review of M6 (verify:M6, 2026-12-04/05). The alarm decides a stop from an engine report, but a show request
// can run in between. While a POST /shows awaits the engine (createShow checks stopping and draining before its
// awaits, never after), the alarm can run; and while the alarm awaits the report (a fetch to the container's
// management port) the Durable Object's input gate is open, so a POST /shows is handled meanwhile. The engine
// counts a show as running only once it is created (ShowService.start puts it in its map after the show's and
// the seats' rows are inserted), so a report read meanwhile says no show runs. ARCHITECTURE.md Section 9: the
// container is stopped when "no show is running and the engine has been idle 5 min (2 min if no show has run
// since the wake)", and a drain stops it "once no show runs ... so no show is cut short by a drain". In the
// first three tests the engine is stopped under a show it has just created and answered 201 for, and the
// visitor's first poll of that show gets 404 show_not_found.
//
// The fourth test is about what the Durable Object counts against a visitor (D25, "exact" in Section 10): a
// show whose 201 the object reads after its container has exited is counted as running for good, so the
// visitor's show time today grows with the wall clock until some later wake's first report ends it then, and
// after 30 minutes the visitor is refused visitor_daily_limit for a show that ran for no time at all.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  MINUTE, SECOND, T0, VISITOR_A, VISITOR_B, hostHarness, setNow, type HostHarness,
} from "./support/fakes";

beforeEach(() => {
  vi.useFakeTimers({ toFake: ["Date"] });
  setNow(T0);
  for (const level of ["log", "warn", "error"] as const) vi.spyOn(console, level).mockImplementation(() => undefined);
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.useRealTimers();
});

interface Gate {
  /** Settles once the matching request has reached the gate. */
  readonly reached: Promise<void>;
  release(): void;
}

/**
 * Holds the first matching request to one container port. "answer-first": the engine answers at once (its
 * state at that moment, as a report is) and the answer reaches the Durable Object on release. "hold-first":
 * the request reaches the engine only on release (as if the engine were still inserting a new show's rows).
 */
function gatePort(h: HostHarness, port: number, matches: (url: URL, method: string) => boolean,
  mode: "answer-first" | "hold-first"): Gate {
  const original = h.container.getTcpPort.bind(h.container);
  let release: () => void = () => undefined;
  const released = new Promise<void>((resolve) => {
    release = resolve;
  });
  let reach: () => void = () => undefined;
  const reached = new Promise<void>((resolve) => {
    reach = resolve;
  });
  let used = false;
  h.container.getTcpPort = (p: number) => {
    const inner = original(p);
    if (p !== port) return inner;
    return {
      fetch: async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
        const request = new Request(input, init);
        if (used || !matches(new URL(request.url), request.method)) return inner.fetch(request);
        used = true;
        if (mode === "answer-first") {
          const answer = await inner.fetch(request);
          reach();
          await released;
          return answer;
        }
        reach();
        await released;
        return inner.fetch(request);
      },
    };
  };
  return { reached, release: () => release() };
}

const isReport = (url: URL): boolean => url.pathname === "/actuator/engine";
const isJoin = (url: URL, method: string): boolean => method === "POST" && url.pathname === "/api/v1/shows";

async function showIdOf(response: Response): Promise<string> {
  return String(((await response.json()) as { showId?: unknown }).showId);
}

function lastStopReason(h: HostHarness): unknown {
  return h.storage.sql.rows("SELECT stop_reason FROM wakes ORDER BY id DESC LIMIT 1")[0]?.stop_reason ?? null;
}

describe("review of M6: a show created while the alarm decides a stop", () => {
  it("the idle stop of a show-less wake does not stop the engine under a show whose creation was under way", async () => {
    const h = await hostHarness();
    // Spring Boot's default graceful shutdown (server.shutdown=graceful in 4.2.0; the engine sets nothing):
    // after SIGTERM the engine still finishes the requests it has, so the Join gets its 201.
    h.container.exitsOnSignal = false;
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    // Ready at T0 + 4 s; the alarm reads the report at T0 + 64 s (idle 64 s, no show) and falls due again at
    // T0 + 2 min, when the engine has been idle 2 minutes with no show (D22, D23).
    await h.advanceTo(T0 + 2 * MINUTE - SECOND);
    expect(h.storage.alarmAt).toBe(T0 + 2 * MINUTE);

    // The visitor taps Join a second before; the engine is still creating the show when the alarm reads its report.
    const join = gatePort(h, 8080, isJoin, "hold-first");
    const pending = h.request("POST", "/api/v1/shows", { key: "join-1" });
    await join.reached;
    setNow(T0 + 2 * MINUTE);
    h.storage.alarmAt = null;
    await h.host.alarm();
    join.release();
    const created = await pending;
    expect(created.status).toBe(201);
    const showId = await showIdOf(created);

    const poll = await h.request("GET", `/api/v1/shows/${showId}/state?since=0`);
    expect({ poll: poll.status, signals: h.container.signals, stopReason: lastStopReason(h) })
      .toEqual({ poll: 200, signals: [], stopReason: null });
  });

  it("the idle stop does not act on a report read before a show created meanwhile", async () => {
    const h = await hostHarness();
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    await h.advanceTo(T0 + 2 * MINUTE - 1);
    expect(h.storage.alarmAt).toBe(T0 + 2 * MINUTE);

    // The engine answers the report at once; the answer reaches the object only after a Join that came in
    // while the alarm waited for it (the input gate is open during the fetch) has created a show.
    const report = gatePort(h, 8081, isReport, "answer-first");
    setNow(T0 + 2 * MINUTE);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    const created = await h.request("POST", "/api/v1/shows", { key: "join-1" });
    expect(created.status).toBe(201);
    const showId = await showIdOf(created);
    report.release();
    await alarm;

    const poll = await h.request("GET", `/api/v1/shows/${showId}/state?since=0`);
    expect({ poll: poll.status, signals: h.container.signals, running: h.container.running, stopReason: lastStopReason(h) })
      .toEqual({ poll: 200, signals: [], running: true, stopReason: null });
  });

  it("a drain does not cut short a show whose creation was under way when the drain began", async () => {
    // Since the daily budget became 45 minutes (2026-12-09), only a wake across 00:00 UTC lives 45 minutes: this one
    // starts at S, 35 minutes before it.
    const S = Date.UTC(2026, 11, 5, 0, 0, 0) - 35 * MINUTE;
    const h = await hostHarness();
    setNow(S);
    // The engine finishes the requests it has before it exits (a graceful shutdown), so the Join still gets its 201.
    h.container.exitsOnSignal = false;
    let first = await h.request("POST", "/api/v1/shows", { key: "first" });
    await h.advanceTo(S + 4 * SECOND);
    first = await h.request("POST", "/api/v1/shows", { key: "first" });
    expect(first.status).toBe(201);
    const firstId = await showIdOf(first);
    // The first visitor plays until S + 41 min (a show request every 5 minutes), then leaves.
    for (let at = S + 5 * MINUTE; at <= S + 40 * MINUTE; at += 5 * MINUTE) {
      await h.advanceTo(at);
      expect((await h.request("GET", `/api/v1/shows/${firstId}/state?since=0`)).status).toBe(200);
    }
    await h.advanceTo(S + 41 * MINUTE);
    expect((await h.request("POST", `/api/v1/shows/${firstId}/leave`)).status).toBe(200);
    // No show runs: the uptime drain falls due at S + 45 min (the idle stop only at S + 46 min).
    await h.advanceTo(S + 45 * MINUTE - SECOND);
    expect(h.storage.alarmAt).toBe(S + 45 * MINUTE);
    expect(h.container.signals).toEqual([]);

    // A second visitor's Join reaches the engine a second before the drain begins; the engine is still
    // creating the show when the alarm reads its report.
    const join = gatePort(h, 8080, isJoin, "hold-first");
    const pending = h.request("POST", "/api/v1/shows", { visitor: VISITOR_B, key: "second" });
    await join.reached;
    setNow(S + 45 * MINUTE);
    h.storage.alarmAt = null;
    await h.host.alarm();
    join.release();
    const created = await pending;
    expect(created.status).toBe(201);
    const showId = await showIdOf(created);

    const poll = await h.request("GET", `/api/v1/shows/${showId}/state?since=0`, { visitor: VISITOR_B });
    expect({ poll: poll.status, signals: h.container.signals, stopReason: lastStopReason(h) })
      .toEqual({ poll: 200, signals: [], stopReason: null });
  });

  it("a show whose 201 is read after its container exited is not counted as running for good", async () => {
    const h = await hostHarness();
    // The engine creates the show and answers; the answer reaches the object just after the container's exit
    // (an out-of-memory kill as 3,000 bots start, say).
    const join = gatePort(h, 8080, isJoin, "answer-first");
    expect((await h.request("POST", "/api/v1/shows", { key: "join-1" })).status).toBe(503);
    await h.advanceTo(T0 + 4 * SECOND);
    const pending = h.request("POST", "/api/v1/shows", { key: "join-1" });
    await join.reached;
    h.container.stopNow(137);
    await new Promise((resolve) => setImmediate(resolve));
    join.release();
    expect((await pending).status).toBe(201);
    expect(h.container.running).toBe(false);

    // Nobody wakes the engine for 31 minutes; then the same visitor comes back to play.
    setNow(T0 + 35 * MINUTE);
    const again = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_A, key: "join-2" });
    const body = (await again.json()) as { code?: unknown };
    expect({ status: again.status, code: body.code, openShows: h.storage.sql.rows(
      "SELECT COUNT(*) AS n FROM visitor_shows WHERE ended_ms IS NULL")[0]?.n })
      .toEqual({ status: 503, code: "engine_waking", openShows: 0 });
  });
});
