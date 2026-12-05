// Review of M6, fourth pass (verify:M6-again-3, 2026-12-05), at 16087e8. The fix of the third review's should-fix
// made the rule of three failed reports count the alarm's own reads, "a minute apart" (Section 9, the alarm's item 3:
// "three failed reports in a row (the alarm's own reads, a minute apart ...)"; TASKS.md, "Third review of M6", fix 1:
// "The rule of three failed reports in a row counts the alarm's own reads, a minute apart, as Section 9 says"). As
// built they are not always a minute apart. The alarm plans its next run from the stats copy (nextAlarmAt's
// `lastReport`), and a failed report leaves the copy as it was. Once the last good report's idle time, carried
// forward, has reached a stop threshold (the 2 minutes of a wake with no show, or the 5 minutes after the last show),
// its due time is in the past, so every alarm after a failed report runs 1 s after the one before. Three failed
// reports then take about 2 s (connection resets) or about 17 s (three 5 s timeouts), and the engine is stopped as
// `reports_failed` under a show made since that report: the visitor got 201, then gets 404.
//
// The window is the portfolio visitor's ordinary flow: an early wake (D22), then a tap on Join a little under two
// minutes later, just before the show-less wake's idle stop would have fallen due; or a visitor who joins in the
// minute before the 5-minute idle stop of the previous visitor's show.
//
// Tests 1 and 2 fail on 16087e8; test 3 (the same outage at an alarm whose copy is not past due) passes there.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { SECOND, T0, VISITOR_A, VISITOR_B, hostHarness, setNow, type HostHarness } from "./support/fakes";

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
async function startShow(h: HostHarness, visitor: string): Promise<string> {
  const key = crypto.randomUUID();
  let answer = await h.request("POST", "/api/v1/shows", { visitor, key });
  for (let tries = 0; answer.status === 503 && tries < 60; tries++) {
    await h.advanceTo(Date.now() + 2 * SECOND);
    answer = await h.request("POST", "/api/v1/shows", { visitor, key });
  }
  expect(answer.status).toBe(201);
  return String((await bodyOf(answer)).showId);
}

const poll = async (h: HostHarness, showId: string, visitor = VISITOR_A): Promise<number> =>
  (await h.request("GET", `/api/v1/shows/${showId}/state?since=0`, { visitor })).status;

function lastStop(h: HostHarness): unknown {
  return h.storage.sql.rows("SELECT stop_reason FROM wakes ORDER BY id DESC LIMIT 1")[0]?.stop_reason ?? null;
}

/** Records when each engine report was asked for (seconds after T0). */
function reportTimes(h: HostHarness): number[] {
  const times: number[] = [];
  const original = h.container.getTcpPort.bind(h.container);
  h.container.getTcpPort = (port: number) => {
    const inner = original(port);
    if (port !== 8081) return inner;
    return {
      fetch: (input: RequestInfo | URL, init?: RequestInit) => {
        const request = new Request(input, init);
        if (new URL(request.url).pathname === "/actuator/engine") times.push((Date.now() - T0) / 1000);
        return inner.fetch(request);
      },
    };
  };
  return times;
}

describe("review of M6, fourth pass: the alarm's failed reports are not always a minute apart", () => {
  it("an early wake, a Join 100 s later, and a 3 s report outage at the idle-stop alarm: the show runs on", async () => {
    const h = await hostHarness();
    const asked = reportTimes(h);
    // The portfolio frames the game: an early wake at T0; ready at T0 + 4 s. The alarm's report at T0 + 64 s says
    // the engine has been idle 64 s with no show since its start, so the next alarm is due at T0 + 120 s (D22's
    // 2 minutes for a wake with no show).
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    await h.advanceTo(T0 + 100 * SECOND);
    expect(h.storage.alarmAt).toBe(T0 + 120 * SECOND);
    // The visitor taps Join at T0 + 100 s: a new show, made and counted.
    const showId = await startShow(h, VISITOR_A);
    expect(await poll(h, showId)).toBe(200);
    // The engine report fails (its port resets the connection) from T0 + 119 s to T0 + 122.5 s; the API answers.
    await h.advanceTo(T0 + 119 * SECOND);
    h.engine.reportMode = "throw";
    await h.advanceTo(T0 + 122.5 * SECOND);
    h.engine.reportMode = "ok";
    const status = await poll(h, showId);
    // Section 9: three failed reports in a row, the alarm's own, a minute apart. On 16087e8 they were read at
    // T0 + 120, 121 and 122 s, and the third stopped the engine under the 22 s old show (poll 404).
    expect({ poll: status, signals: h.container.signals, stopReason: lastStop(h) },
      `engine reports asked at T0 + ${asked.join(", ")} s`).toEqual({ poll: 200, signals: [], stopReason: null });
  });

  it("a Join 5 s before the 5-minute idle stop, and a 3.5 s report outage at that alarm: the show runs on", async () => {
    const h = await hostHarness();
    // Visitor B plays from T0 + 4 s and leaves at T0 + 10 s; the engine is idle from then. The alarm reads a report
    // every minute; the one at T0 + 304 s says idle 294 s, so the next alarm is due at T0 + 310 s.
    const first = await startShow(h, VISITOR_B);
    setNow(T0 + 10 * SECOND);
    expect((await h.request("POST", `/api/v1/shows/${first}/leave`, { visitor: VISITOR_B })).status).toBe(200);
    await h.advanceTo(T0 + 305 * SECOND);
    expect(h.storage.alarmAt).toBe(T0 + 310 * SECOND);
    const asked = reportTimes(h);
    // Visitor A joins at T0 + 305 s: a new show, made and counted.
    const showId = await startShow(h, VISITOR_A);
    // The engine report fails from T0 + 309 s to T0 + 312.5 s.
    await h.advanceTo(T0 + 309 * SECOND);
    h.engine.reportMode = "throw";
    await h.advanceTo(T0 + 312.5 * SECOND);
    h.engine.reportMode = "ok";
    const status = await poll(h, showId);
    // On 16087e8 the alarm read at T0 + 310, 311 and 312 s and stopped the engine under the 7 s old show.
    expect({ poll: status, signals: h.container.signals, stopReason: lastStop(h) },
      `engine reports asked at T0 + ${asked.join(", ")} s`).toEqual({ poll: 200, signals: [], stopReason: null });
  });

  it("(passes on 16087e8) the same outage at an alarm whose report copy is not past due: the show runs on", async () => {
    const h = await hostHarness();
    const first = await startShow(h, VISITOR_B);
    setNow(T0 + 10 * SECOND);
    expect((await h.request("POST", `/api/v1/shows/${first}/leave`, { visitor: VISITOR_B })).status).toBe(200);
    // The report at T0 + 184 s says idle 174 s: the next alarm is the minute's, at T0 + 244 s (its stop would be due
    // at T0 + 310 s).
    await h.advanceTo(T0 + 200 * SECOND);
    expect(h.storage.alarmAt).toBe(T0 + 244 * SECOND);
    const asked = reportTimes(h);
    const showId = await startShow(h, VISITOR_A);
    await h.advanceTo(T0 + 243 * SECOND);
    h.engine.reportMode = "throw";
    await h.advanceTo(T0 + 246.5 * SECOND);
    h.engine.reportMode = "ok";
    const status = await poll(h, showId);
    // One failed alarm report; the next is a minute later.
    expect({ poll: status, signals: h.container.signals, stopReason: lastStop(h), asked, next: h.storage.alarmAt })
      .toEqual({ poll: 200, signals: [], stopReason: null, asked: [244], next: T0 + 304 * SECOND });
  });
});
