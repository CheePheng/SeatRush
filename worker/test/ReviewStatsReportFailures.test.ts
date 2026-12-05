// Review of M6, third pass (verify:M6-again-2, 2026-12-05), at 177143e. Three problems the earlier reviews did not
// look at, each run in a set order with the fakes:
//
// 1. GET /engine/stats refreshes the stats copy through the alarm's readReport(), and a failed refresh adds to the
//    same count, `failed_reports`, that stops the engine at three "in a row". Section 9 gives that rule to the alarm
//    ("Each run: ... reads the engine report ... stops the container when ... three failed reports in a row", and
//    "its alarm reads one every minute, and three failures in a row stop the engine"): about three minutes of failed
//    reports. But the engineer view asks for the stats every 5 s while the visitor's show runs (Appendix A), and
//    while reports fail the copy never gets newer, so every poll reads again and fails again. Two such polls and one
//    failed alarm report stop the engine: after a report outage of 13 s every running show is cut short (the
//    visitor's next poll gets 404 show_not_found), stop reason `reports_failed`. Test 2, the same outage with no
//    engineer view open, passes on 177143e: the engine runs on, as the design says.
// 2. Section 9: the stats copy "is refreshed at most every 5 s". /engine/stats requests that come while a refresh is
//    on its way each read a report of their own (nothing marks one as on its way), so five engineer views polling at
//    that moment make five reads, and while reports fail each adds a failure to the count of problem 1.
// 3. D25 and Section 10 call the visitor's hourly limit exact. A show whose 201 the object never read (the engine
//    made it, then the connection broke or the 30 s timeout ran out, so forward() answers 500) is not counted, and
//    its replay to a retry with the same key is not counted either (only a 201 that is not a replay counts). Until
//    the next report lists it, the visitor's hour misses that show: with 9 counted shows a new Join makes an 11th.
//
// Tests 1, 3 and 4 fail on 177143e; test 2 passes there, as it should.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { MINUTE, SECOND, T0, VISITOR_A, flush, hostHarness, isEngineReport, setNow, type HostHarness } from "./support/fakes";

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

function lastStopReason(h: HostHarness): unknown {
  return h.storage.sql.rows("SELECT stop_reason FROM wakes ORDER BY id DESC LIMIT 1")[0]?.stop_reason ?? null;
}

function failedReports(h: HostHarness): unknown {
  return h.storage.sql.rows("SELECT value FROM host_state WHERE key = 'failed_reports'")[0]?.value ?? null;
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

const state = (h: HostHarness, showId: string): Promise<Response> =>
  h.request("GET", `/api/v1/shows/${showId}/state?since=0`);

const stats = (h: HostHarness): Promise<Response> => h.request("GET", "/api/v1/engine/stats");

const reportReads = (h: HostHarness): number =>
  h.engine.managementPaths.filter((path) => path === "/actuator/engine").length;

/** Holds every engine report request until release (the engine takes a moment to answer); counts those held. */
function holdReports(h: HostHarness): { held(): number; release(): void } {
  const original = h.container.getTcpPort.bind(h.container);
  let release: () => void = () => undefined;
  const released = new Promise<void>((resolve) => {
    release = resolve;
  });
  let held = 0;
  h.container.getTcpPort = (port: number) => {
    const inner = original(port);
    if (port !== 8081) return inner;
    return {
      fetch: async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
        const request = new Request(input, init);
        if (!isEngineReport(new URL(request.url))) return inner.fetch(request);
        held++;
        await released;
        return inner.fetch(request);
      },
    };
  };
  return { held: () => held, release: () => release() };
}

/** The engine makes the show of the Join with `key`, then the connection breaks before its 201 reaches the object. */
function loseAnswer(h: HostHarness, key: string): void {
  const original = h.container.getTcpPort.bind(h.container);
  let lost = false;
  h.container.getTcpPort = (port: number) => {
    const inner = original(port);
    if (port !== 8080) return inner;
    return {
      fetch: async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
        const request = new Request(input, init);
        const mine = !lost && request.method === "POST" && request.headers.get("idempotency-key") === key;
        const answer = await inner.fetch(request);
        if (!mine) return answer;
        lost = true;
        await answer.body?.cancel();
        throw new TypeError("connection reset after the engine answered (test)");
      },
    };
  };
}

describe("review of M6, third pass: the engine report's failures, the stats copy and a lost 201", () => {
  it("a 13 s report outage while the engineer view is open does not stop the engine at one failed alarm report", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    // Ready, and the show made, at T0 + 4 s; from then the alarm reads the report every minute, at T0 + 4 s + n min.
    await h.advanceTo(T0 + 64 * SECOND);
    // The visitor plays on (their page polls the show) with the engineer view open (/engine/stats every 5 s).
    for (let at = T0 + 65 * SECOND; at <= T0 + 110 * SECOND; at += 5 * SECOND) {
      await h.advanceTo(at);
      expect((await state(h, showId)).status).toBe(200);
      expect((await stats(h)).status).toBe(200);
    }
    // From T0 + 112 s to T0 + 125 s the engine report fails (its port resets the connection); the API answers.
    await h.advanceTo(T0 + 112 * SECOND);
    h.engine.reportMode = "throw";
    for (let at = T0 + 115 * SECOND; at <= T0 + 120 * SECOND; at += 5 * SECOND) {
      await h.advanceTo(at);
      expect((await state(h, showId)).status).toBe(200);
      expect((await stats(h)).status).toBe(200);
    }
    await h.advanceTo(T0 + 124 * SECOND); // The alarm's first failed report.
    await h.advanceTo(T0 + 125 * SECOND);
    h.engine.reportMode = "ok";
    const poll = (await state(h, showId)).status;
    // Section 9: the alarm reads a report every minute, and three failures in a row stop the engine; one does not.
    expect({ poll, signals: h.container.signals, stopReason: lastStopReason(h) })
      .toEqual({ poll: 200, signals: [], stopReason: null });
  });

  it("(passes on 177143e) the same outage with no engineer view open: the engine runs on", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    await h.advanceTo(T0 + 64 * SECOND);
    for (let at = T0 + 65 * SECOND; at <= T0 + 110 * SECOND; at += 5 * SECOND) {
      await h.advanceTo(at);
      expect((await state(h, showId)).status).toBe(200);
    }
    await h.advanceTo(T0 + 112 * SECOND);
    h.engine.reportMode = "throw";
    for (let at = T0 + 115 * SECOND; at <= T0 + 120 * SECOND; at += 5 * SECOND) {
      await h.advanceTo(at);
      expect((await state(h, showId)).status).toBe(200);
    }
    await h.advanceTo(T0 + 124 * SECOND);
    const failedAfterAlarm = failedReports(h);
    await h.advanceTo(T0 + 125 * SECOND);
    h.engine.reportMode = "ok";
    const poll = (await state(h, showId)).status;
    expect({ failedAfterAlarm, poll, signals: h.container.signals, stopReason: lastStopReason(h) })
      .toEqual({ failedAfterAlarm: "1", poll: 200, signals: [], stopReason: null });
  });

  it("reads one report for /engine/stats requests that come while a refresh is on its way", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    await h.advanceTo(T0 + 70 * SECOND);
    expect((await state(h, showId)).status).toBe(200);
    const before = reportReads(h);
    // The copy is 6 s old and the show is active: the next stats request refreshes it. The engine takes a moment to
    // answer, and meanwhile four more engineer views poll.
    const hold = holdReports(h);
    const polls = Array.from({ length: 5 }, () => stats(h));
    for (let i = 0; i < 50 && hold.held() < 5; i++) await flush();
    const reachedEngine = hold.held();
    hold.release();
    const statuses = (await Promise.all(polls)).map((answer) => answer.status);
    // Section 9: "refreshed at most every 5 s".
    expect({ statuses, reads: reportReads(h) - before, reachedEngine })
      .toEqual({ statuses: [200, 200, 200, 200, 200], reads: 1, reachedEngine: 1 });
  });

  it("counts against the visitor's hour a show whose 201 never reached the object, so a new Join is refused at 10", async () => {
    const h = await hostHarness();
    h.engine.showMs = 40 * SECOND;
    // Nine shows in 32 minutes, one every 4 minutes (within the Worker's 5 starts a minute), each counted.
    await startShow(h, "show-1");
    for (let n = 2; n <= 9; n++) {
      await h.advanceTo(T0 + 4 * SECOND + (n - 1) * 4 * MINUTE);
      expect((await h.request("POST", "/api/v1/shows", { key: `show-${n}` })).status).toBe(201);
    }
    await h.advanceTo(T0 + 4 * SECOND + 36 * MINUTE + 10 * SECOND);
    // The 10th Join: the engine makes the show, then the connection breaks before its 201 reaches the object.
    loseAnswer(h, "show-10");
    const lost = (await h.request("POST", "/api/v1/shows", { key: "show-10" })).status;
    // The game tries again with the same key 2 s later; on 177143e the engine replays the 201, which is not counted.
    // (Its answer is left open here: a fix that counts the show may refuse it.)
    await h.advanceTo(Date.now() + 2 * SECOND);
    await h.request("POST", "/api/v1/shows", { key: "show-10" });
    // Then a reload: a new page, a new key.
    await h.advanceTo(Date.now() + 2 * SECOND);
    const eleventh = (await h.request("POST", "/api/v1/shows", { key: "show-11" })).status;
    const visitorShows = [...h.engine.shows.values()].filter((show) => show.visitor === VISITOR_A).length;
    // D25 and Section 10: 10 shows an hour per visitor, exactly.
    expect({ lost, eleventh, visitorShows }).toEqual({ lost: 500, eleventh: 429, visitorShows: 10 });
  });
});
