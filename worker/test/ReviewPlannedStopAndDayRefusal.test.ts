// Review of M6, fifth pass (verify:M6-again-4, 2026-12-06), at 763f98d. Two claims of the fourth round's fix that do not
// hold in a corner each.
//
// 1. "After a failed report the alarm reads again a minute later ... Only a stop that needs no report (3 h, the
//    10-minute rule, a drain's 30 minutes) comes sooner, and it is recorded under its own rule" (Section 9, item 3);
//    decideStop's comment: "a stop for failed reports always rests on reads a minute apart". nextAlarmAt plans the
//    sooner alarm for the 10-minute rule's time as it was when the alarm was planned. A show request that comes before
//    that alarm puts the rule off, and the alarm then reads a report anyway, a second after the failed one: three failed
//    reads take about 61 s, not two minutes from the first to the third, and the third stops the engine under the show
//    that request made (201, then 404). The 10-minute rule falls due while the engine runs only when the engine reports
//    a show nobody asks about (D23's "an engine that wrongly reports a show"), so this test makes the fake engine's
//    show stuck. (The same happens when 00:00 UTC cancels a planned 3 h stop: the alarm planned for it reads a report.)
//
// 2. "A refusal's Retry-After is the earliest the refusal may end ... With the counted shows alone at the limit, it is
//    ... 00:00 UTC for the day" (Section 9; TASKS.md, Status of 2026-12-06 and "Fourth review of M6", fix 4). The
//    counted shows' time today includes a show the engine has ended but whose end the object learns only from its next
//    report, up to a minute later: until then it counts that show as running. A visitor who finishes a show and taps
//    "Play again" within that minute, near their 30 minutes, is told 00:00 UTC (16 hours away here), and the refusal
//    ends at the next report. The fourth review's minor 4 was this symptom for the hour.
//
// Both tests fail on 763f98d.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { MINUTE, SECOND, T0, VISITOR_A, VISITOR_B, hostHarness, setNow, type HostHarness } from "./support/fakes";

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
async function startShow(h: HostHarness, visitor: string, key: string = crypto.randomUUID()): Promise<string> {
  let answer = await h.request("POST", "/api/v1/shows", { visitor, key });
  for (let tries = 0; answer.status === 503 && tries < 60; tries++) {
    await h.advanceTo(Date.now() + 2 * SECOND);
    answer = await h.request("POST", "/api/v1/shows", { visitor, key });
  }
  expect(answer.status).toBe(201);
  return String((await bodyOf(answer)).showId);
}

const poll = async (h: HostHarness, showId: string, visitor: string): Promise<number> =>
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

describe("review of M6, fifth pass", () => {
  it("an alarm planned for the 10-minute rule, which a Join puts off, reads 1 s after a failed report: 3 failed reads in 61 s", async () => {
    const h = await hostHarness();
    h.engine.stuck = true;
    // Visitor A's show, made at T0 + 4 s; the alarm reads a report at T0 + 64 s and every minute after. A polls once
    // at T0 + 5 s and never again, and the engine goes on reporting the show as running (D23's wrong report), so only
    // the 10-minute rule, due at T0 + 605 s, would stop it.
    const first = await startShow(h, VISITOR_A);
    setNow(T0 + 5 * SECOND);
    expect(await poll(h, first, VISITOR_A)).toBe(200);
    await h.advanceTo(T0 + 600 * SECOND);
    expect(h.storage.alarmAt).toBe(T0 + 604 * SECOND);
    const asked = reportTimes(h);
    // The engine report fails from T0 + 603 s to T0 + 666 s, a little over a minute; the API answers throughout.
    await h.advanceTo(T0 + 603 * SECOND);
    h.engine.reportMode = "throw";
    // The read at T0 + 604 s fails; the alarm is planned for the 10-minute rule at T0 + 605 s.
    await h.advanceTo(T0 + 604.5 * SECOND);
    // Visitor B joins at T0 + 604.5 s: a new show, made and counted, and the 10-minute rule put off.
    const second = await startShow(h, VISITOR_B);
    await h.advanceTo(T0 + 630 * SECOND);
    const playing = await poll(h, second, VISITOR_B);
    await h.advanceTo(T0 + 666 * SECOND);
    h.engine.reportMode = "ok";
    const after = await poll(h, second, VISITOR_B);
    // Section 9: three failed reports in a row, the alarm's own reads, a minute apart, and only a stop that needs no
    // report comes sooner. A minute apart, this outage covers two reads (T0 + 604 and 664 s), and B's show runs on.
    // On 763f98d the alarm read at T0 + 604, 605 and 665 s, and the third read stopped the engine under B's 61 s old
    // show: { after: 404, signals: [15], stopReason: "reports_failed" }.
    expect({ playing, after, signals: h.container.signals, stopReason: lastStop(h) },
      `engine reports asked at T0 + ${asked.join(", ")} s`)
      .toEqual({ playing: 200, after: 200, signals: [], stopReason: null });
  });

  it("a visitor near their 30 minutes, whose show the engine has just ended, is told 00:00 UTC though the refusal ends at the next report", async () => {
    const h = await hostHarness();
    // 29 min 30 s of visitor A's shows today, counted by an earlier wake (07:20 to 07:49:30 UTC).
    h.storage.sql.rows("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
      "earlier", VISITOR_A, T0 - 40 * MINUTE, T0 - 10 * MINUTE - 30 * SECOND, T0 - 10 * MINUTE - 30 * SECOND);
    // A plays a short show: made and counted at T0 + 4 s, ended by the engine at T0 + 20 s (the visitor has finished,
    // D21). The object learns of the end from the alarm's next report, at T0 + 64 s.
    const show = await startShow(h, VISITOR_A);
    setNow(T0 + 20 * SECOND);
    expect((await h.request("POST", `/api/v1/shows/${show}/leave`, { visitor: VISITOR_A })).status).toBe(200);
    // At T0 + 40 s A taps "Play again". True show time today: 29 min 46 s. Counted: 29 min 30 s plus the show as
    // running for 36 s, 30 min 6 s.
    setNow(T0 + 40 * SECOND);
    const refused = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_A, key: "again-1" });
    const body = await bodyOf(refused);
    const told = { status: refused.status, code: body.code, retryAfter: refused.headers.get("retry-after"),
      reopensAt: body.reopensAt };
    // The report at T0 + 64 s ends the show at T0 + 20 s, and the refusal is over: A plays again at T0 + 70 s.
    await h.advanceTo(T0 + 70 * SECOND);
    const again = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_A, key: "again-2" });
    // The refusal ended 24 s after it was given. On 763f98d it said Retry-After 57560 and reopensAt 00:00 UTC.
    const withinAMinute = Number(told.retryAfter) <= 60 && Date.parse(String(told.reopensAt)) <= T0 + 100 * SECOND;
    expect({ status: told.status, code: told.code, withinAMinute, again: again.status },
      `told Retry-After ${String(told.retryAfter)}, reopensAt ${String(told.reopensAt)} at T0 + 40 s`)
      .toEqual({ status: 429, code: "visitor_daily_limit", withinAMinute: true, again: 201 });
  });
});
