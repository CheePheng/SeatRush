// EngineHost, the one Durable Object (Section 9; D22 to D25), on a fake container over a fake engine and on
// real SQLite: waking for a show, each stop rule as the alarm meets it, the alarm's own guarantees, the
// daily budget with no alarm running, the rollover at 00:00 UTC, the uptime and deploy drains, the visitor
// limits, the show-less wake cap, the stats copy, what reaches the engine, (since M6's review) a show
// created while the alarm decides a stop, what is decided after an await (its second review), (its third)
// failed engine reports, the stats copy's refreshes, Joins whose answer was lost, and a test for each guard
// that had none, (its fourth) failed reports a minute apart and the limits' Retry-After, (its fifth) an alarm
// sooner than a minute after a failed report and the day's refusal for a show the engine may have ended, and
// (its sixth) the day's known show time from the askings of reports, never an answer's arrival.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { HostStore } from "../src/host-store";
import {
  HOUR, MINUTE, SECOND, T0, VISITOR_A, VISITOR_B, flush, holdPort, hostHarness, hostNamespace, isEngineReport, isJoin,
  isReadiness, setNow, workerHarness, type HostHarness,
} from "./support/fakes";
import { sqlStorage } from "./support/sql";

const MIDNIGHT = Date.UTC(2026, 11, 5, 0, 0, 0);
const MIDNIGHT_ISO = "2026-12-05T00:00:00.000Z";
const FIRST_IMAGE = "registry.test/seat-rush/engine@sha256:1111";

const logs: string[] = [];

beforeEach(() => {
  vi.useFakeTimers({ toFake: ["Date"] });
  setNow(T0);
  logs.length = 0;
  for (const level of ["log", "warn", "error"] as const) {
    vi.spyOn(console, level).mockImplementation((...args: unknown[]) => {
      logs.push(args.map(String).join(" "));
    });
  }
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.useRealTimers();
});

interface Wake {
  id: number;
  startedMs: number;
  readyMs: number | null;
  endedMs: number | null;
  kind: string;
  showRan: boolean;
  stopReason: string | null;
  outcome: string | null;
}

const orNull = (value: unknown): number | null => (value === null ? null : Number(value));

function wakes(h: HostHarness): Wake[] {
  return h.storage.sql.rows("SELECT * FROM wakes ORDER BY id").map((row) => ({
    id: Number(row.id),
    startedMs: Number(row.started_ms),
    readyMs: orNull(row.ready_ms),
    endedMs: orNull(row.ended_ms),
    kind: String(row.kind),
    showRan: row.show_ran === 1,
    stopReason: row.stop_reason === null ? null : String(row.stop_reason),
    outcome: row.outcome === null ? null : String(row.outcome),
  }));
}

function lastWake(h: HostHarness): Wake {
  const wake = wakes(h).at(-1);
  if (!wake) throw new Error("no wake");
  return wake;
}

/** A closed awake interval stored as if an earlier wake had run (no alarm or container involved). */
function storeInterval(h: HostHarness, startedMs: number, endedMs: number): void {
  h.storage.sql.rows(
    "INSERT INTO wakes (started_ms, ready_ms, ended_ms, seen_ms, kind, show_ran, outcome) VALUES (?, ?, ?, ?, 'show', 1, 'exited')",
    startedMs, startedMs + 4 * SECOND, endedMs, endedMs);
}

async function bodyOf(response: Response): Promise<Record<string, unknown>> {
  return (await response.json()) as Record<string, unknown>;
}

/** POST /shows until the engine is ready and creates the show (the game's retry on engine_waking). */
async function startShow(h: HostHarness, visitor = VISITOR_A, key: string = crypto.randomUUID()): Promise<string> {
  let answer = await h.request("POST", "/api/v1/shows", { visitor, key });
  for (let tries = 0; answer.status === 503 && tries < 60; tries++) {
    expect((await bodyOf(answer)).code).toBe("engine_waking");
    expect(answer.headers.get("retry-after")).toBe("2");
    await h.advanceTo(Date.now() + 2 * SECOND);
    answer = await h.request("POST", "/api/v1/shows", { visitor, key });
  }
  expect(answer.status).toBe(201);
  return String((await bodyOf(answer)).showId);
}

const state = (h: HostHarness, showId: string, visitor = VISITOR_A): Promise<Response> =>
  h.request("GET", `/api/v1/shows/${showId}/state?since=0`, { visitor });

const leave = (h: HostHarness, showId: string, visitor = VISITOR_A): Promise<Response> =>
  h.request("POST", `/api/v1/shows/${showId}/leave`, { visitor });

/** A player still in the show: a show request every `every` up to `until`, the alarms running between. */
async function keepPlaying(h: HostHarness, showId: string, until: number, every = 5 * MINUTE): Promise<void> {
  for (let at = Date.now() + every; at <= until; at += every) {
    await h.advanceTo(at);
    expect((await state(h, showId)).status).toBe(200);
  }
  await h.advanceTo(until);
}

async function status(h: HostHarness): Promise<Record<string, unknown>> {
  const response = await h.request("GET", "/api/v1/status");
  expect(response.status).toBe(200);
  return bodyOf(response);
}

describe("waking", () => {
  it("answers /status from its own state, and status, stats and show routes never wake the engine", async () => {
    const h = await hostHarness();
    expect(await status(h)).toEqual({
      engine: "asleep",
      awakeForMs: null,
      boxOffice: "open",
      reopensAt: null,
      typicalWakeMs: null,
      wakesMeasured: 0,
      latestWakeAt: null,
      latestWakeMs: null,
      budget: { usedTodayMs: 0, closesAtMs: 40 * MINUTE, stopsAtMs: 45 * MINUTE },
      limits: { showsPerHourPerVisitor: 10, showMinutesPerDayPerVisitor: 30, sleepsAfterLastShowMs: 5 * MINUTE,
        awakeMinutesPerDay: 45 },
      hostColo: null,
    });
    const stats = await h.request("GET", "/api/v1/engine/stats");
    expect(stats.status).toBe(503);
    expect(await bodyOf(stats)).toMatchObject({ code: "engine_asleep" });
    const show = "/api/v1/shows/00000000-0000-4000-8000-000000000001";
    for (const answer of [await h.request("GET", `${show}/state`), await h.request("POST", `${show}/skip`),
      await h.request("POST", `${show}/leave`)]) {
      expect(answer.status).toBe(404);
      expect(await bodyOf(answer)).toMatchObject({ code: "show_not_found" });
    }
    expect(h.container.starts).toHaveLength(0);
    expect(h.engine.managementPaths).toHaveLength(0);
    expect(h.storage.alarmAt).toBeNull();
  });

  it("starts the container for POST /shows, answers engine_waking until the engine is ready, then forwards it", async () => {
    const h = await hostHarness();
    const first = await h.request("POST", "/api/v1/shows", { key: "show-key-1" });
    expect(first.status).toBe(503);
    expect(first.headers.get("retry-after")).toBe("2");
    expect(await bodyOf(first)).toMatchObject({ code: "engine_waking" });
    expect(h.container.starts).toEqual([{ image: FIRST_IMAGE, instance: "basic", enableInternet: false }]);
    expect(h.container.inactivityTimeouts).toEqual([5 * MINUTE]);
    expect(h.storage.alarmAt).toBe(T0 + 2 * SECOND);
    expect((await status(h)).engine).toBe("waking");
    expect(h.engine.apiRequests).toHaveLength(0);

    await h.advanceTo(T0 + 4 * SECOND);
    const created = await h.request("POST", "/api/v1/shows", { key: "show-key-1" });
    expect(created.status).toBe(201);
    expect(h.container.starts).toHaveLength(1);
    const reached = h.engine.apiRequests[0];
    expect([...(reached?.headers.keys() ?? [])].sort())
      .toEqual(["content-type", "idempotency-key", "x-engine-api", "x-visitor"]);
    expect(reached?.headers.get("x-engine-api")).toBe("1");
    expect(reached?.headers.get("x-visitor")).toBe(VISITOR_A);
    expect(reached?.headers.get("idempotency-key")).toBe("show-key-1");
    expect(await status(h)).toMatchObject({ engine: "ready", awakeForMs: 0, typicalWakeMs: 4_000, wakesMeasured: 1,
      latestWakeAt: new Date(T0).toISOString(), latestWakeMs: 4_000 });
    expect(lastWake(h)).toMatchObject({ kind: "show", startedMs: T0, readyMs: T0 + 4 * SECOND, endedMs: null,
      showRan: true });
  });

  it("an early wake starts the engine once, and says when it is ready", async () => {
    const h = await hostHarness();
    const first = await h.request("POST", "/api/v1/wake");
    expect(first.status).toBe(202);
    expect(await first.json()).toEqual({ engine: "waking", prewake: true });
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    expect(h.container.starts).toHaveLength(1);
    await h.advanceTo(T0 + 4 * SECOND);
    const ready = await h.request("POST", "/api/v1/wake");
    expect(ready.status).toBe(200);
    expect(await ready.json()).toEqual({ engine: "ready", prewake: true });
    expect(lastWake(h)).toMatchObject({ kind: "prewake", readyMs: T0 + 4 * SECOND });
  });

  it("gives the latest wake's time beside the median of the latest ones (M9 records three wakes)", async () => {
    const h = await hostHarness();
    const measured: number[] = [];
    for (const readyAfterMs of [3 * SECOND, 7 * SECOND, SECOND]) {
      h.engine.readyAfterMs = readyAfterMs;
      const start = Date.now();
      expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
      await h.advanceTo(start + 10 * SECOND);
      measured.push((lastWake(h).readyMs ?? 0) - lastWake(h).startedMs);
      expect(await status(h)).toMatchObject({ latestWakeMs: measured.at(-1), wakesMeasured: measured.length });
      await h.advanceTo(start + 5 * MINUTE);
      expect(lastWake(h).stopReason).toBe("idle_no_show");
    }
    // Probed every 2 s while waking.
    expect(measured).toEqual([4 * SECOND, 8 * SECOND, 2 * SECOND]);
    expect(await status(h)).toMatchObject({ latestWakeMs: 2 * SECOND, typicalWakeMs: 4 * SECOND, wakesMeasured: 3 });
  });

  it("refuses POST /shows with no visitor", async () => {
    const h = await hostHarness();
    const answer = await h.host.fetch(new Request("http://engine/api/v1/shows", { method: "POST",
      headers: { "content-type": "application/json", "idempotency-key": "k" }, body: "{}" }));
    expect(answer.status).toBe(400);
    expect(h.container.starts).toHaveLength(0);
  });

  it("makes one random salt per UTC day and keeps no old one", async () => {
    const h = await hostHarness();
    const today = h.host.daySalt();
    expect(today.day).toBe("2026-12-04");
    expect(today.salt).toMatch(/^[0-9a-f]{64}$/);
    expect(h.host.daySalt()).toEqual(today);
    setNow(MIDNIGHT);
    const tomorrow = h.host.daySalt();
    expect(tomorrow.day).toBe("2026-12-05");
    expect(tomorrow.salt).not.toBe(today.salt);
    expect(h.storage.sql.rows("SELECT day FROM salts")).toEqual([{ day: "2026-12-05" }]);
  });
});

describe("the idle stop, from the engine report (D23)", () => {
  it("stops 5 minutes after the last show ended", async () => {
    const h = await hostHarness();
    h.engine.showMs = 3 * MINUTE;
    await startShow(h);
    await h.advanceTo(T0 + 30 * MINUTE);
    // The show ran from T0 + 4 s (the engine was ready) and ended 3 minutes later.
    const ended = T0 + 4 * SECOND + 3 * MINUTE;
    expect(lastWake(h)).toMatchObject({ stopReason: "idle", endedMs: ended + 5 * MINUTE, outcome: "exited" });
    expect(h.container.signals).toEqual([15]);
    expect(h.container.running).toBe(false);
    expect(h.storage.alarmAt).toBeNull();
    expect(h.storage.sql.rows("SELECT started_ms, ended_ms FROM visitor_shows"))
      .toEqual([{ started_ms: T0 + 4 * SECOND, ended_ms: ended }]);
  });

  it("stops 2 minutes after a wake that started no show", async () => {
    const h = await hostHarness();
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    await h.advanceTo(T0 + 10 * MINUTE);
    expect(lastWake(h)).toMatchObject({ kind: "prewake", showRan: false, stopReason: "idle_no_show",
      endedMs: T0 + 2 * MINUTE });
  });

  it("stops after 10 minutes with no show request, though the engine reports a show running", async () => {
    const h = await hostHarness();
    h.engine.stuck = true;
    const showId = await startShow(h);
    await h.advanceTo(T0 + 9 * MINUTE);
    expect((await state(h, showId)).status).toBe(200);
    await h.advanceTo(T0 + 40 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "no_show_requests", endedMs: T0 + 19 * MINUTE });
  });

  it("stops after 3 failed engine reports in a row; a good report starts the count again", async () => {
    const h = await hostHarness();
    h.engine.stuck = true;
    const showId = await startShow(h);
    // Ready at T0 + 4 s: from then the alarm reads the report every minute, at T0 + 4 s + n minutes.
    const failed = (): unknown => h.storage.sql.rows("SELECT value FROM host_state WHERE key = 'failed_reports'")[0]?.value;
    h.engine.reportMode = "error";
    await h.advanceTo(T0 + 2 * MINUTE + 5 * SECOND);
    expect(failed()).toBe("2");
    h.engine.reportMode = "ok";
    await h.advanceTo(T0 + 3 * MINUTE + 5 * SECOND);
    expect(failed()).toBe("0");
    h.engine.reportMode = "garbage";
    await h.advanceTo(T0 + 4 * MINUTE + 5 * SECOND);
    expect(failed()).toBe("1");
    h.engine.reportMode = "throw";
    expect((await state(h, showId)).status).toBe(200);
    await h.advanceTo(T0 + 9 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "reports_failed", endedMs: T0 + 6 * MINUTE + 4 * SECOND });
  });

  it("an engineer view polling /engine/stats and /status every 5 s for 10 minutes does not keep the engine awake", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    await h.advanceTo(T0 + 2 * MINUTE);
    expect((await leave(h, showId)).status).toBe(200);
    const left = Date.now();
    const showTraffic = h.engine.apiRequests.length;
    let stoppedAt: number | null = null;
    for (let at = left; at <= left + 10 * MINUTE; at += 5 * SECOND) {
      await h.advanceTo(at);
      const stats = await h.request("GET", "/api/v1/engine/stats");
      const now = await status(h);
      if (stoppedAt === null && !h.container.running) stoppedAt = at;
      expect(stats.status).toBe(h.container.running ? 200 : 503);
      expect(now.engine).toBe(h.container.running ? "ready" : "asleep");
    }
    expect(stoppedAt).toBe(left + 5 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "idle", endedMs: left + 5 * MINUTE });
    expect(h.container.starts).toHaveLength(1);
    expect(h.engine.apiRequests).toHaveLength(showTraffic);
  });
});

describe("the alarm (Section 9)", () => {
  it("still leaves the next alarm set when its handler throws, and the stop still completes", async () => {
    const h = await hostHarness();
    await h.request("POST", "/api/v1/wake");
    h.container.signalThrows = new Error("signal failed (test)");
    await h.advanceTo(T0 + 2 * MINUTE);
    expect(h.alarmErrors).toHaveLength(1);
    expect(String(h.alarmErrors[0])).toContain("signal failed (test)");
    expect(h.container.running).toBe(true);
    expect(h.storage.alarmAt).toBe(T0 + 2 * MINUTE + 2 * SECOND);
    await h.advanceTo(T0 + 3 * MINUTE);
    expect(h.container.destroys).toBe(1);
    expect(lastWake(h)).toMatchObject({ stopReason: "idle_no_show", endedMs: T0 + 2 * MINUTE + 10 * SECOND });
    expect(h.storage.alarmAt).toBeNull();
  });

  it("with its storage failing, it throws and the next alarm is still set", async () => {
    const h = await hostHarness();
    await h.request("POST", "/api/v1/wake");
    await h.advanceTo(T0 + 5 * SECOND);
    expect(h.storage.alarmAt).toBe(T0 + 64 * SECOND);
    h.storage.sql.failing(true);
    await h.advanceTo(T0 + 64 * SECOND);
    h.storage.sql.failing(false);
    expect(h.alarmErrors).toHaveLength(1);
    expect(h.storage.alarmAt).toBe(T0 + 66 * SECOND);
    await h.advanceTo(T0 + 10 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "idle_no_show", endedMs: T0 + 2 * MINUTE });
  });

  it("a request re-arms a missing alarm while the engine runs, and sets none while it sleeps", async () => {
    const h = await hostHarness();
    await status(h);
    expect(h.storage.alarmAt).toBeNull();
    const showId = await startShow(h);
    h.storage.alarmAt = null;
    await h.advanceTo(T0 + 30 * SECOND);
    expect(h.storage.alarmAt).toBeNull();
    expect((await leave(h, showId)).status).toBe(200);
    expect(h.storage.alarmAt).toBe(T0 + 90 * SECOND);
    await h.advanceTo(T0 + 20 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "idle", endedMs: T0 + 30 * SECOND + 5 * MINUTE });
  });
});

describe("where the object runs (hostColo, Section 14; M9)", () => {
  const TRACE = "https://trace.test/cdn-cgi/trace";

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("asks the trace once and keeps its colo; with no COLO_TRACE_URL (development) it asks nothing", async () => {
    const asked: string[] = [];
    vi.stubGlobal("fetch", (input: RequestInfo | URL) => {
      asked.push(String(input));
      return Promise.resolve(new Response("fl=1\nh=trace.test\nts=1\nvisit_scheme=https\ncolo=SIN\nloc=SG\n"));
    });
    const plain = await hostHarness();
    expect((await status(plain)).hostColo).toBeNull();
    expect(asked).toEqual([]);
    const h = await hostHarness({ env: { COLO_TRACE_URL: TRACE } });
    expect((await status(h)).hostColo).toBe("SIN");
    setNow(T0 + 2 * MINUTE);
    expect((await status(h)).hostColo).toBe("SIN");
    await h.restart();
    expect((await status(h)).hostColo).toBe("SIN");
    expect({ asked, starts: h.container.starts.length }).toEqual({ asked: [TRACE], starts: 0 });
  });

  it("after a failed ask, or a trace with no colo, asks again at most once a minute", async () => {
    let answer = (): Promise<Response> => Promise.reject(new TypeError("network down (test)"));
    const asked: number[] = [];
    vi.stubGlobal("fetch", () => {
      asked.push(Date.now());
      return answer();
    });
    const h = await hostHarness({ env: { COLO_TRACE_URL: TRACE } });
    expect((await status(h)).hostColo).toBeNull();
    setNow(T0 + MINUTE - 1);
    expect((await status(h)).hostColo).toBeNull();
    answer = () => Promise.resolve(new Response("no colo here"));
    setNow(T0 + MINUTE);
    expect((await status(h)).hostColo).toBeNull();
    answer = () => Promise.resolve(new Response("colo=NRT\n"));
    setNow(T0 + 2 * MINUTE);
    expect((await status(h)).hostColo).toBe("NRT");
    expect(asked).toEqual([T0, T0 + MINUTE, T0 + 2 * MINUTE]);
  });
});

describe("the daily budget (D24), from the stored intervals", () => {
  it("with no alarm running, closes the box office at 40 minutes and stops the engine at 45", async () => {
    // 2 h 50 min and 3 h until 2026-12-09, when the budget was lowered so that nothing is spent past the $5 plan.
    const h = await hostHarness();
    storeInterval(h, T0 - 5 * HOUR, T0 - 4 * HOUR - 30 * MINUTE);
    h.engine.stuck = true;
    const showId = await startShow(h);
    // 30 minutes stored, and awake since T0. From here no alarm runs: only requests.
    setNow(T0 + 10 * MINUTE - 1);
    expect((await status(h)).boxOffice).toBe("open");
    setNow(T0 + 10 * MINUTE);
    expect(await status(h)).toMatchObject({ engine: "ready", boxOffice: "closed", reopensAt: MIDNIGHT_ISO,
      budget: { usedTodayMs: 40 * MINUTE } });
    const refused = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B });
    expect(refused.status).toBe(503);
    expect(refused.headers.get("retry-after")).toBe(String((MIDNIGHT - T0 - 10 * MINUTE) / SECOND));
    expect(await bodyOf(refused)).toMatchObject({ code: "closed_for_today", reopensAt: MIDNIGHT_ISO });
    const wake = await h.request("POST", "/api/v1/wake");
    expect(wake.status).toBe(503);
    expect(await bodyOf(wake)).toMatchObject({ code: "closed_for_today" });
    // The show already running goes on until 45 minutes.
    setNow(T0 + 15 * MINUTE - 1);
    expect((await state(h, showId)).status).toBe(200);
    expect(h.container.running).toBe(true);
    setNow(T0 + 15 * MINUTE);
    const stopped = await state(h, showId);
    expect(stopped.status).toBe(503);
    expect(await bodyOf(stopped)).toMatchObject({ code: "closed_for_today" });
    expect(h.container.signals).toEqual([15]);
    expect(lastWake(h)).toMatchObject({ stopReason: "budget", endedMs: T0 + 15 * MINUTE });
    expect(await status(h)).toMatchObject({ engine: "asleep", boxOffice: "closed", budget: { usedTodayMs: 45 * MINUTE } });
    expect(logs.some((line) => line.includes("the day's 45 minutes are used"))).toBe(true);
    expect(h.alarmErrors).toHaveLength(0);
  });

  it("rolls over at 00:00 UTC", async () => {
    const h = await hostHarness();
    storeInterval(h, T0 - 4 * HOUR, T0 - HOUR);
    setNow(MIDNIGHT - SECOND);
    const late = await h.request("POST", "/api/v1/shows");
    expect(late.status).toBe(503);
    expect(late.headers.get("retry-after")).toBe("1");
    expect(await bodyOf(late)).toMatchObject({ code: "closed_for_today", reopensAt: MIDNIGHT_ISO });
    expect(await status(h)).toMatchObject({ boxOffice: "closed", budget: { usedTodayMs: 3 * HOUR } });
    setNow(MIDNIGHT);
    expect(await status(h)).toMatchObject({ boxOffice: "open", reopensAt: null, budget: { usedTodayMs: 0 } });
    const early = await h.request("POST", "/api/v1/shows");
    expect(early.status).toBe(503);
    expect(await bodyOf(early)).toMatchObject({ code: "engine_waking" });
    expect(h.container.starts).toHaveLength(1);
  });

  it("counts only today's part of a wake that runs across 00:00 UTC", async () => {
    const h = await hostHarness();
    setNow(MIDNIGHT - 10 * MINUTE);
    const showId = await startShow(h);
    await keepPlaying(h, showId, MIDNIGHT + 5 * MINUTE);
    expect(await status(h)).toMatchObject({ engine: "ready", budget: { usedTodayMs: 5 * MINUTE } });
  });
});

describe("the drains (Section 9)", () => {
  // Since the daily budget became 45 minutes (2026-12-09), only a wake that runs across 00:00 UTC lives 45 minutes:
  // these wakes start 35 minutes before it, so neither day's part reaches the budget's stop before the drain's.
  const S = MIDNIGHT - 35 * MINUTE;

  it("drains at 45 minutes of uptime: no new shows, the running show goes on, and the engine stops when it ends", async () => {
    const h = await hostHarness();
    setNow(S);
    const showId = await startShow(h);
    await keepPlaying(h, showId, S + 45 * MINUTE - SECOND);
    expect((await status(h)).engine).toBe("ready");
    await h.advanceTo(S + 45 * MINUTE);
    expect((await status(h)).engine).toBe("restarting");
    const refused = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B });
    expect(refused.status).toBe(503);
    expect(refused.headers.get("retry-after")).toBe("10");
    expect(await bodyOf(refused)).toMatchObject({ code: "engine_restarting" });
    const wake = await h.request("POST", "/api/v1/wake");
    expect(wake.status).toBe(200);
    expect(await wake.json()).toEqual({ engine: "restarting", prewake: false });
    expect((await state(h, showId)).status).toBe(200);
    await h.advanceTo(S + 50 * MINUTE);
    expect(h.container.running).toBe(true);
    expect((await leave(h, showId)).status).toBe(200);
    // Stopped 3 minutes after the show's end (the drain's grace; a minute until M6's second review).
    await h.advanceTo(S + 54 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "drained", endedMs: S + 53 * MINUTE });
    const next = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B });
    expect(await bodyOf(next)).toMatchObject({ code: "engine_waking" });
    expect(h.container.starts).toHaveLength(2);
  });

  it("stops a drain 30 minutes after it began, even with a show still running", async () => {
    const h = await hostHarness();
    setNow(S);
    h.engine.stuck = true;
    const showId = await startShow(h);
    await keepPlaying(h, showId, S + 74 * MINUTE);
    expect(h.container.running).toBe(true);
    await h.advanceTo(S + 80 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "drained", endedMs: S + 75 * MINUTE });
  });

  it("drains when a deploy changes the image, and the next wake starts the new one", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    h.container.images = { engine: "registry.test/seat-rush/engine@sha256:2222" };
    await h.advanceTo(T0 + 70 * SECOND);
    expect((await status(h)).engine).toBe("restarting");
    expect(await bodyOf(await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B })))
      .toMatchObject({ code: "engine_restarting" });
    expect((await leave(h, showId)).status).toBe(200);
    await h.advanceTo(T0 + 5 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "drained", endedMs: T0 + 70 * SECOND + 3 * MINUTE });
    expect(await bodyOf(await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B })))
      .toMatchObject({ code: "engine_waking" });
    expect(h.container.starts[1]).toEqual({ image: "registry.test/seat-rush/engine@sha256:2222", instance: "basic",
      enableInternet: false });
  });

  it("drains an engine that speaks another API version", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    h.engine.apiVersion = 2;
    const answer = await state(h, showId);
    expect(answer.status).toBe(503);
    expect(await bodyOf(answer)).toMatchObject({ code: "engine_restarting" });
    expect((await status(h)).engine).toBe("restarting");
    const end = Date.now();
    h.engine.endShow(showId, end);
    await h.advanceTo(T0 + 5 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "drained", endedMs: end + 3 * MINUTE });
  });

  it("stops a drained engine 3 minutes after the last show ended, so a page back from its pause still gets the result", async () => {
    // M6's review, minor 5: the drain stopped the engine at the first alarm whose report showed no show running,
    // so an alarm between a show's end and the page's next poll (every second) lost the show's result (404). Its
    // second review, minor 5: a minute was not enough either, since a page hidden when its show ended polls again
    // only when it is shown, which the engine waits for up to the 3 minutes of pause (D19, D21).
    const h = await hostHarness();
    setNow(S);
    // Created at S + 4 s, when the engine is ready: the show ends by itself at S + 46 min 34 s.
    h.engine.showMs = 46 * MINUTE + 30 * SECOND;
    const end = S + 4 * SECOND + 46 * MINUTE + 30 * SECOND;
    const showId = await startShow(h);
    await keepPlaying(h, showId, S + 46 * MINUTE);
    expect((await status(h)).engine).toBe("restarting");
    // An alarm a second after the show's end, before the page polls again.
    setNow(end + SECOND);
    h.storage.alarmAt = null;
    await h.host.alarm();
    expect(h.container.signals).toEqual([]);
    // The page was hidden when the show ended, and is shown again 2 min 59 s later; the alarms ran meanwhile.
    await h.advanceTo(end + 3 * MINUTE - SECOND);
    expect(h.container.signals).toEqual([]);
    const back = await state(h, showId);
    expect(back.status).toBe(200);
    expect(await bodyOf(back)).toMatchObject({ phase: "ended" });
    await h.advanceTo(end + 5 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "drained", endedMs: end + 3 * MINUTE });
  });
});

describe("stopping (Section 9)", () => {
  it("stops a wake that is not ready 90 s after the start, and does not count it as a measured wake", async () => {
    const h = await hostHarness();
    h.engine.neverReady = true;
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    await h.advanceTo(T0 + 5 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "wake_timeout", readyMs: null, endedMs: T0 + 90 * SECOND });
    expect(await status(h)).toMatchObject({ engine: "asleep", typicalWakeMs: null, wakesMeasured: 0 });
  });

  it("sends SIGTERM, and destroys a container still running 10 s later", async () => {
    const h = await hostHarness();
    h.container.exitsOnSignal = false;
    await h.request("POST", "/api/v1/wake");
    await h.advanceTo(T0 + 2 * MINUTE);
    expect(h.container.signals).toEqual([15]);
    expect(h.container.running).toBe(true);
    expect((await status(h)).engine).toBe("restarting");
    expect(await bodyOf(await h.request("POST", "/api/v1/shows"))).toMatchObject({ code: "engine_restarting" });
    await h.advanceTo(T0 + 3 * MINUTE);
    expect(h.container.destroys).toBe(1);
    expect(lastWake(h)).toMatchObject({ stopReason: "idle_no_show", endedMs: T0 + 2 * MINUTE + 10 * SECOND });
  });

  it("closes the awake interval when monitor() says the container exited, and ends its shows", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    await h.advanceTo(T0 + 2 * MINUTE);
    h.container.stopNow(137);
    await flush();
    expect(lastWake(h)).toMatchObject({ endedMs: T0 + 2 * MINUTE, outcome: "exited: exit code 137", stopReason: null });
    expect((await status(h)).engine).toBe("asleep");
    expect((await state(h, showId)).status).toBe(404);
    expect(h.storage.sql.rows("SELECT ended_ms FROM visitor_shows")).toEqual([{ ended_ms: T0 + 2 * MINUTE }]);
    await h.advanceTo(T0 + 5 * MINUTE);
    expect(h.storage.alarmAt).toBeNull();
  });

  it("counts a show whose 201 arrives after its container exited as ended then, with no show time", async () => {
    // M6's review, should-fix 3: such a show was counted as running for good.
    const h = await hostHarness();
    expect((await h.request("POST", "/api/v1/shows", { key: "join-1" })).status).toBe(503);
    await h.advanceTo(T0 + 4 * SECOND);
    const join = holdPort(h, 8080, isJoin, "answer-first");
    const pending = h.request("POST", "/api/v1/shows", { key: "join-1" });
    await join.reached;
    setNow(T0 + 5 * SECOND);
    h.container.stopNow(137);
    await flush();
    expect(lastWake(h)).toMatchObject({ endedMs: T0 + 5 * SECOND, outcome: "exited: exit code 137" });
    setNow(T0 + 6 * SECOND);
    join.release();
    expect((await pending).status).toBe(201);
    expect(h.storage.sql.rows("SELECT started_ms, ended_ms FROM visitor_shows"))
      .toEqual([{ started_ms: T0 + 6 * SECOND, ended_ms: T0 + 6 * SECOND }]);
    // It still counts as one of the visitor's shows this hour (the engine created it).
    expect(h.storage.sql.rows("SELECT COUNT(*) AS n FROM visitor_shows WHERE visitor = ?", VISITOR_A)).toEqual([{ n: 1 }]);
  });

  it("after the object restarts, watches the running container and sets the inactivity timeout again", async () => {
    const h = await hostHarness();
    await startShow(h);
    expect(h.container.monitors).toBe(1);
    await h.restart();
    expect(h.container.monitors).toBe(2);
    expect(h.container.inactivityTimeouts).toEqual([5 * MINUTE, 5 * MINUTE]);
    await h.advanceTo(T0 + MINUTE);
    h.container.stopNow(0);
    await flush();
    expect(lastWake(h)).toMatchObject({ endedMs: T0 + MINUTE, outcome: "exited" });
  });

  it("ends the interval of a container that went with no monitor() call at its last sight, plus 5 minutes at most", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    await h.advanceTo(T0 + 3 * MINUTE);
    expect((await state(h, showId)).status).toBe(200);
    // The object is evicted and its container stops; no alarm and no monitor() see it go.
    h.storage.alarmAt = null;
    h.container.running = false;
    h.engine.halt();
    await h.restart();
    setNow(T0 + 30 * MINUTE);
    expect((await status(h)).engine).toBe("asleep");
    expect(lastWake(h)).toMatchObject({ endedMs: T0 + 8 * MINUTE, outcome: "found stopped" });
    expect(await status(h)).toMatchObject({ budget: { usedTodayMs: 8 * MINUTE } });
  });
});

describe("the HTTP transport of local development", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("still believes the engine runs after the object is evicted, and stops believing it on the idle rule", async () => {
    const h = await hostHarness({ transport: "http" });
    const wake = await h.request("POST", "/api/v1/wake");
    expect(wake.status).toBe(200);
    expect(await wake.json()).toEqual({ engine: "ready", prewake: true });
    await h.advanceTo(T0 + 40 * SECOND);
    // workerd evicts an idle object; the next request or alarm gets a new instance.
    await h.restart();
    expect((await status(h)).engine).toBe("ready");
    expect(lastWake(h)).toMatchObject({ endedMs: null, outcome: null });
    // The engine has run since a minute before the wake, with no show: idle 2 minutes at T0 + 60 s.
    await h.advanceTo(T0 + 10 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "idle_no_show", endedMs: T0 + MINUTE, outcome: "exited" });
    expect((await status(h)).engine).toBe("asleep");
    expect(h.engine.bootedAt).not.toBeNull();
    expect(h.container.starts).toHaveLength(0);
  });

  it("does not believe it after a stopped session: the wake ends at its last sight plus 5 minutes", async () => {
    const h = await hostHarness({ transport: "http" });
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(200);
    setNow(T0 + 30 * SECOND);
    expect((await status(h)).engine).toBe("ready");
    // wrangler dev stops here with the engine believed awake: no alarm runs until the next session.
    setNow(T0 + 3 * HOUR);
    await h.restart();
    expect(await status(h)).toMatchObject({ engine: "asleep", boxOffice: "open",
      budget: { usedTodayMs: 30 * SECOND + 5 * MINUTE } });
    expect(lastWake(h)).toMatchObject({ endedMs: T0 + 30 * SECOND + 5 * MINUTE, outcome: "found stopped" });
    // The next wake is believed again.
    const again = await h.request("POST", "/api/v1/wake");
    expect(await again.json()).toEqual({ engine: "ready", prewake: true });
    expect((await status(h)).engine).toBe("ready");
  });
});

describe("the visitor limits (D25)", () => {
  it("allows 10 shows an hour per visitor; a replay of a counted show is not counted again; the 11th waits for the hour", async () => {
    const h = await hostHarness();
    h.engine.showMs = 20 * SECOND;
    const first = T0 + 4 * SECOND;
    const keys: string[] = [];
    for (let i = 0; i < 9; i++) {
      // The first wakes the engine at T0 and is created when it is ready, at T0 + 4 s.
      if (i > 0) await h.advanceTo(first + i * MINUTE);
      keys.push(crypto.randomUUID());
      await startShow(h, VISITOR_A, keys[i]);
    }
    // The same request again (a retry): the engine replays it, and its show, counted already, is not counted again.
    await h.advanceTo(first + 8 * MINUTE + 30 * SECOND);
    const replay = await h.request("POST", "/api/v1/shows", { key: keys[8] });
    expect(replay.status).toBe(201);
    expect(replay.headers.get("idempotency-replayed")).toBe("true");
    await h.advanceTo(first + 9 * MINUTE);
    await startShow(h);
    expect(h.storage.sql.rows("SELECT COUNT(*) AS n FROM visitor_shows WHERE visitor = ?", VISITOR_A))
      .toEqual([{ n: 10 }]);
    await h.advanceTo(first + 9 * MINUTE + 30 * SECOND);
    const refused = await h.request("POST", "/api/v1/shows");
    expect(refused.status).toBe(429);
    expect(refused.headers.get("retry-after")).toBe("3030");
    expect(await bodyOf(refused)).toMatchObject({ code: "visitor_hourly_limit", limit: 10, retryAfterSeconds: 3030 });
    expect((await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B })).status).toBe(201);
    await h.advanceTo(first + HOUR - SECOND);
    expect((await h.request("POST", "/api/v1/shows")).status).toBe(429);
    await h.advanceTo(first + HOUR);
    expect(await bodyOf(await h.request("POST", "/api/v1/shows"))).toMatchObject({ code: "engine_waking" });
  });

  it("allows 30 minutes of shows a day per visitor, and more after 00:00 UTC", async () => {
    const h = await hostHarness();
    const first = await startShow(h);
    await keepPlaying(h, first, T0 + 20 * MINUTE + 4 * SECOND);
    await startShow(h);
    // Two shows running: 20 + 0 minutes used at T0 + 20 min 4 s, 25 + 5 = 30 five minutes later.
    await h.advanceTo(T0 + 25 * MINUTE + 3 * SECOND);
    expect((await state(h, first)).status).toBe(200);
    await h.advanceTo(T0 + 25 * MINUTE + 4 * SECOND);
    const refused = await h.request("POST", "/api/v1/shows");
    expect(refused.status).toBe(429);
    const wait = Math.ceil((MIDNIGHT - (T0 + 25 * MINUTE + 4 * SECOND)) / SECOND);
    expect(refused.headers.get("retry-after")).toBe(String(wait));
    expect(await bodyOf(refused)).toMatchObject({ code: "visitor_daily_limit", minutes: 30, reopensAt: MIDNIGHT_ISO });
    expect((await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B })).status).toBe(201);
    await h.advanceTo(MIDNIGHT);
    expect(await bodyOf(await h.request("POST", "/api/v1/shows"))).toMatchObject({ code: "engine_waking" });
  });

  it("counts a show's time up to when the engine says it ended, not up to the next report", async () => {
    // M6's review, minor 4: a show was ended at the report that no longer listed it, up to the alarm's minute later.
    const h = await hostHarness();
    h.engine.showMs = 50 * SECOND;
    await startShow(h);
    // Created at T0 + 4 s and ended at T0 + 54 s; the alarm reads the report at T0 + 64 s.
    await h.advanceTo(T0 + 2 * MINUTE);
    expect(h.storage.sql.rows("SELECT visitor, started_ms, ended_ms FROM visitor_shows"))
      .toEqual([{ visitor: VISITOR_A, started_ms: T0 + 4 * SECOND, ended_ms: T0 + 54 * SECOND }]);
    // A show the object never counted (its 201 lost, say) is added from the report, with its own times: it ran
    // from T0 + 2 min to T0 + 2 min 20 s, and the alarm reads it at T0 + 3 min 4 s.
    await h.advanceTo(T0 + 2 * MINUTE + 30 * SECOND);
    h.engine.endShow(h.engine.createShow(VISITOR_B, T0 + 2 * MINUTE), T0 + 2 * MINUTE + 20 * SECOND);
    await h.advanceTo(T0 + 3 * MINUTE + 10 * SECOND);
    expect(h.storage.sql.rows("SELECT started_ms, ended_ms FROM visitor_shows WHERE visitor = ?", VISITOR_B))
      .toEqual([{ started_ms: T0 + 2 * MINUTE, ended_ms: T0 + 2 * MINUTE + 20 * SECOND }]);
  });

  it("ends a show at the report that no longer lists it when the engine does not say when it ended", async () => {
    // An engine from before M6's review (a deploy's old container): its report has no endedShows.
    const h = await hostHarness();
    h.engine.listsEndedShows = false;
    h.engine.showMs = 50 * SECOND;
    await startShow(h);
    await h.advanceTo(T0 + 2 * MINUTE);
    expect(h.storage.sql.rows("SELECT started_ms, ended_ms FROM visitor_shows"))
      .toEqual([{ started_ms: T0 + 4 * SECOND, ended_ms: T0 + 64 * SECOND }]);
  });
});

describe("the show-less wake cap (D22)", () => {
  it("after 20 wakes with no show today, an early wake starts nothing, but a show still wakes the engine", async () => {
    // Since the budget became 45 minutes (2026-12-09), 20 show-less wakes stopped after their 2 minutes use the 40
    // minutes that close the box office first; so the cap is met here by wakes whose container exits once ready.
    const h = await hostHarness();
    for (let i = 0; i < 20; i++) {
      const answer = await h.request("POST", "/api/v1/wake");
      expect(answer.status, `wake ${i + 1}`).toBe(202);
      await h.advanceTo(Date.now() + 4 * SECOND);
      h.container.stopNow(137);
      await flush();
      await h.advanceTo(Date.now() + MINUTE);
      expect(h.container.running).toBe(false);
    }
    expect(wakes(h).filter((wake) => !wake.showRan)).toHaveLength(20);
    const capped = await h.request("POST", "/api/v1/wake");
    expect(capped.status).toBe(200);
    expect(await capped.json()).toEqual({ engine: "asleep", prewake: false });
    expect(h.container.starts).toHaveLength(20);
    expect(await bodyOf(await h.request("POST", "/api/v1/shows"))).toMatchObject({ code: "engine_waking" });
    expect(h.container.starts).toHaveLength(21);
    await h.advanceTo(MIDNIGHT);
    const tomorrow = await h.request("POST", "/api/v1/wake");
    expect(tomorrow.status).toBe(202);
    expect(await tomorrow.json()).toEqual({ engine: "waking", prewake: true });
  });
});

describe("/engine/stats (Section 9)", () => {
  it("answers from the stats copy, without visitor hashes, read at most every 5 s while a show is active", async () => {
    const h = await hostHarness();
    await startShow(h);
    const reads = (): number => h.engine.managementPaths.filter((path) => path === "/actuator/engine").length;
    const before = reads();
    const start = Date.now();
    let last: Record<string, unknown> = {};
    for (let i = 0; i <= 10; i++) {
      setNow(start + i * SECOND);
      const answer = await h.request("GET", "/api/v1/engine/stats");
      expect(answer.status).toBe(200);
      const text = await answer.text();
      expect(text).not.toContain(VISITOR_A);
      last = JSON.parse(text) as Record<string, unknown>;
    }
    expect(reads() - before).toBe(3);
    expect(Object.keys(last).sort()).toEqual(["ageMs", "engine", "runningShows", "stats"]);
    expect(last).toMatchObject({ engine: "ready", runningShows: 1, ageMs: 0 });
    // A minute after the last show request, the view gets the copy and the engine is not asked.
    const quiet = reads();
    for (let i = 0; i <= 10; i++) {
      setNow(start + 2 * MINUTE + i * SECOND);
      expect((await h.request("GET", "/api/v1/engine/stats")).status).toBe(200);
    }
    expect(reads()).toBe(quiet);
  });
});

describe("the Worker and the Durable Object together", () => {
  it("a show reaches the engine with no address, forwarding or location data, and nothing of the visitor is logged", async () => {
    const h = await hostHarness();
    const worker = workerHarness(hostNamespace(h));
    const headers = {
      "X-Forwarded-For": "203.0.113.7", "X-Real-IP": "203.0.113.7", "True-Client-IP": "203.0.113.7",
      "CF-IPCountry": "XX", "CF-Ray": "8f00000000000000-SIN", Cookie: "a=b", "User-Agent": "test",
      "X-Visitor": "chosen-by-the-visitor", "X-Engine-Api": "9", "Idempotency-Key": "worker-key-1",
    };
    expect((await worker.fetch("POST", "/api/v1/shows", { headers })).status).toBe(503);
    await h.advanceTo(T0 + 4 * SECOND);
    const created = await worker.fetch("POST", "/api/v1/shows", { headers });
    expect(created.status).toBe(201);
    const { showId, buyerToken } = (await created.json()) as { showId: string; buyerToken: string };
    expect((await worker.fetch("GET", `/api/v1/shows/${showId}/state?since=0`, { headers })).status).toBe(200);
    expect((await worker.fetch("POST", `/api/v1/shows/${showId}/leave`, { headers })).status).toBe(200);
    await h.advanceTo(T0 + 10 * MINUTE);
    expect(h.container.running).toBe(false);

    expect(h.engine.apiRequests).toHaveLength(3);
    const visitor = h.engine.apiRequests[0]?.headers.get("x-visitor") ?? "";
    expect(visitor).toMatch(/^[0-9a-f]{64}$/);
    for (const reached of h.engine.apiRequests) {
      for (const name of reached.headers.keys()) {
        expect(["content-type", "idempotency-key", "x-engine-api", "x-visitor"]).toContain(name);
      }
      expect(reached.headers.get("x-engine-api")).toBe("1");
      expect(reached.headers.get("x-visitor")).toBe(visitor);
      expect((reached as unknown as { cf?: unknown }).cf).toBeUndefined();
      expect(JSON.stringify([...reached.headers])).not.toContain("203.0.113.7");
    }
    expect(logs.some((line) => line.includes("waking the engine"))).toBe(true);
    expect(logs.some((line) => line.includes("stopping the engine"))).toBe(true);
    for (const line of logs) {
      expect(line).not.toContain(visitor);
      expect(line).not.toContain("203.0.113.7");
      expect(line).not.toContain(buyerToken);
      expect(line).not.toContain("worker-key-1");
    }
  });
});

describe("a show created while the alarm decides a stop (M6's review)", () => {
  // The review's own tests are in ReviewShowCreationRace.test.ts; these cover the rest of the fix.

  it("a Join the engine refuses while the alarm reads its report puts the idle stop off by a second only", async () => {
    const h = await hostHarness();
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    await h.advanceTo(T0 + 2 * MINUTE - 1);
    expect(h.storage.alarmAt).toBe(T0 + 2 * MINUTE);
    // Both show slots are taken (another engine's state, as far as this test goes): the engine answers server_full.
    h.engine.full = true;
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    setNow(T0 + 2 * MINUTE);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    const refused = await h.request("POST", "/api/v1/shows", { key: "join-1" });
    expect(refused.status).toBe(503);
    expect(await bodyOf(refused)).toMatchObject({ code: "server_full" });
    report.release();
    await alarm;
    // The report may have missed a show the Join created, so the alarm did not stop on it, and looks again a second later.
    expect(h.container.signals).toEqual([]);
    expect(h.storage.alarmAt).toBe(T0 + 2 * MINUTE + SECOND);
    await h.advanceTo(T0 + 5 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "idle_no_show", endedMs: T0 + 2 * MINUTE + SECOND });
  });

  it("a report asked for before a show was counted does not end that show", async () => {
    const h = await hostHarness();
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    await h.advanceTo(T0 + MINUTE);
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    setNow(T0 + 64 * SECOND);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    setNow(T0 + 64 * SECOND + 200);
    const created = await h.request("POST", "/api/v1/shows", { key: "join-1" });
    expect(created.status).toBe(201);
    report.release();
    await alarm;
    expect(h.storage.sql.rows("SELECT started_ms, ended_ms FROM visitor_shows"))
      .toEqual([{ started_ms: T0 + 64 * SECOND + 200, ended_ms: null }]);
    expect(logs.filter((line) => line.includes("a show ended"))).toEqual([]);
    // The next report lists it, and the engine stays awake while it runs.
    await h.advanceTo(T0 + 10 * MINUTE);
    expect(h.container.running).toBe(true);
    expect(h.storage.sql.rows("SELECT ended_ms FROM visitor_shows")).toEqual([{ ended_ms: null }]);
  });

  it("refuses a show whose request waited for readiness while its wake was stopped, and does not count that wake", async () => {
    const h = await hostHarness();
    h.container.exitsOnSignal = false;
    h.engine.neverReady = true;
    expect((await h.request("POST", "/api/v1/shows", { key: "late" })).status).toBe(503);
    await h.advanceTo(T0 + 90 * SECOND - 1);
    // The visitor's retry asks for readiness, and its answer (ready) reaches the object only after the alarm has
    // stopped the wake for its 90 s, its own probe having found the engine not ready.
    h.engine.neverReady = false;
    const probe = holdPort(h, 8081, isReadiness, "answer-first");
    const pending = h.request("POST", "/api/v1/shows", { key: "late" });
    await probe.reached;
    h.engine.neverReady = true;
    setNow(T0 + 90 * SECOND);
    h.storage.alarmAt = null;
    await h.host.alarm();
    expect(h.container.signals).toEqual([15]);
    probe.release();
    const answer = await pending;
    expect(answer.status).toBe(503);
    expect(await bodyOf(answer)).toMatchObject({ code: "engine_restarting" });
    expect(h.engine.apiRequests).toHaveLength(0);
    await h.advanceTo(T0 + 5 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "wake_timeout", readyMs: null });
    expect(await status(h)).toMatchObject({ engine: "asleep", typicalWakeMs: null, wakesMeasured: 0 });
  });
});

/** A show the object counted for a visitor earlier (an earlier wake's), ended 20 s after it started. */
function countedShow(h: HostHarness, showId: string, visitor: string, startedMs: number): void {
  h.storage.sql.rows("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
    showId, visitor, startedMs, startedMs + 20 * SECOND, startedMs + 20 * SECOND);
}

function visitorShows(h: HostHarness, visitor: string): unknown {
  return h.storage.sql.rows("SELECT COUNT(*) AS n FROM visitor_shows WHERE visitor = ?", visitor)[0]?.n;
}

/**
 * Like holdPort's "answer-first", but only the answer's body waits: its status and headers reach the object at once,
 * and the body when the test lets it go (the object reading a 201's body while the input gate is open).
 */
function holdAnswerBody(h: HostHarness, port: number, matches: (url: URL, method: string) => boolean):
  { reached: Promise<void>; release(): void } {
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
        const answer = await inner.fetch(request);
        const text = await answer.text();
        const body = new ReadableStream<Uint8Array>({
          async pull(controller) {
            reach();
            await released;
            controller.enqueue(new TextEncoder().encode(text));
            controller.close();
          },
        }, { highWaterMark: 0 });
        return new Response(body, { status: answer.status, headers: answer.headers });
      },
    };
  };
  return { reached, release: () => release() };
}

describe("what is done after an await is decided on the state after it (M6's second review)", () => {
  // The review's own tests are in ReviewAlarmAfterAwait.test.ts (the alarm's decisions, the report's writes and the
  // early wake's answer); these cover the other places that acted on what they had read before an await.

  it("an early wake whose ready answer is read after the container exited answers asleep, not ready", async () => {
    const h = await hostHarness();
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    await h.advanceTo(T0 + 3 * SECOND);
    // A second early wake (another tab) asks for readiness; the engine answers ready, and the container is killed
    // before the answer reaches the object.
    const probe = holdPort(h, 8081, isReadiness, "answer-first");
    const pending = h.request("POST", "/api/v1/wake");
    await probe.reached;
    h.container.stopNow(137);
    await flush();
    probe.release();
    const answer = await pending;
    expect({ status: answer.status, body: await bodyOf(answer) })
      .toEqual({ status: 200, body: { engine: "asleep", prewake: false } });
    expect(await status(h)).toMatchObject({ engine: "asleep", wakesMeasured: 0 });
  });

  it("a show request answered engine_restarting before the container exited leaves no drain behind", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    // The engine speaks another API version (it answers engine_restarting), and the answer to a poll reaches the
    // object only after the container has exited.
    h.engine.apiVersion = 2;
    const poll = holdPort(h, 8080, (url) => url.pathname.endsWith("/state"), "answer-first");
    const pending = state(h, showId);
    await poll.reached;
    h.container.stopNow(137);
    await flush();
    poll.release();
    expect(await bodyOf(await pending)).toMatchObject({ code: "engine_restarting" });
    // A drain written now would outlive the wake and refuse every Join while the engine sleeps.
    h.engine.apiVersion = 1;
    const join = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B });
    expect({ code: (await bodyOf(join)).code, starts: h.container.starts.length, engine: (await status(h)).engine })
      .toEqual({ code: "engine_waking", starts: 2, engine: "waking" });
  });

  it("an image check answered before the container exited leaves no drain behind", async () => {
    const h = await hostHarness();
    await startShow(h);
    // A deploy changes the image; the alarm's inspect() is answered with the running (old) image, and the answer
    // reaches the object only after the container has exited.
    h.container.images = { engine: "registry.test/seat-rush/engine@sha256:2222" };
    const inspect = h.container.inspect.bind(h.container);
    let release: () => void = () => undefined;
    const released = new Promise<void>((resolve) => {
      release = resolve;
    });
    let reach: () => void = () => undefined;
    const reached = new Promise<void>((resolve) => {
      reach = resolve;
    });
    h.container.inspect = async () => {
      const answer = await inspect();
      reach();
      await released;
      return answer;
    };
    const due = h.storage.alarmAt ?? 0;
    expect(due).toBeGreaterThan(Date.now());
    setNow(due);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await reached;
    h.container.stopNow(137);
    await flush();
    release();
    await alarm;
    h.container.inspect = inspect;
    const join = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B });
    expect({ code: (await bodyOf(join)).code, starts: h.container.starts.length })
      .toEqual({ code: "engine_waking", starts: 2 });
  });

  it("/engine/stats whose report is read after the container exited answers asleep, not the gone engine's numbers", async () => {
    const h = await hostHarness();
    await startShow(h);
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    const pending = h.request("GET", "/api/v1/engine/stats");
    await report.reached;
    h.container.stopNow(137);
    await flush();
    report.release();
    const answer = await pending;
    expect({ status: answer.status, code: (await bodyOf(answer)).code }).toEqual({ status: 503, code: "engine_asleep" });
  });

  it("a Join whose wait for readiness crosses 40 minutes of the day's budget gets closed_for_today", async () => {
    const h = await hostHarness();
    // Earlier wakes today: 40 minutes less 3 s of awake time (2 h 50 min less 3 s until the budget was lowered).
    storeInterval(h, T0 - 4 * HOUR, T0 - 4 * HOUR + 40 * MINUTE - 3 * SECOND);
    expect((await h.request("POST", "/api/v1/shows", { key: "late" })).status).toBe(503);
    await h.advanceTo(T0 + 2 * SECOND);
    // The retry passes the budget at 39 min 59.5 s, and its readiness answer comes at 40 min 0.5 s.
    setNow(T0 + 2 * SECOND + 500);
    const probe = holdPort(h, 8081, isReadiness, "hold-first");
    const pending = h.request("POST", "/api/v1/shows", { key: "late" });
    await probe.reached;
    setNow(T0 + 3 * SECOND + 500);
    probe.release();
    const answer = await pending;
    expect({ status: answer.status, code: (await bodyOf(answer)).code, forwarded: h.engine.apiRequests.length })
      .toEqual({ status: 503, code: "closed_for_today", forwarded: 0 });
  });

  it("a Join that waited for readiness while the visitor's other Join made the hour's 10th show is refused", async () => {
    const h = await hostHarness();
    for (let i = 0; i < 9; i++) countedShow(h, `earlier-${i}`, VISITOR_A, T0 - 50 * MINUTE + i * MINUTE);
    expect((await h.request("POST", "/api/v1/shows", { key: "first" })).status).toBe(503);
    await h.advanceTo(T0 + 2 * SECOND);
    // A second tab's Join passes the limit (9 shows this hour) and waits for readiness...
    setNow(T0 + 2 * SECOND + 500);
    const probe = holdPort(h, 8081, isReadiness, "hold-first");
    const second = h.request("POST", "/api/v1/shows", { key: "second" });
    await probe.reached;
    // ...while the first tab's retry finds the engine ready and makes the 10th.
    setNow(T0 + 3 * SECOND + 500);
    expect((await h.request("POST", "/api/v1/shows", { key: "first" })).status).toBe(201);
    probe.release();
    const answer = await second;
    // The first of the ten leaves the hour at T0 + 10 min.
    expect({ status: answer.status, code: (await bodyOf(answer)).code, retryAfter: answer.headers.get("retry-after"),
      shows: visitorShows(h, VISITOR_A) })
      .toEqual({ status: 429, code: "visitor_hourly_limit", retryAfter: "597", shows: 10 });
  });

  it("counts a visitor's Join on its way to the engine against the hour, but not against a retry with its own key", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    for (let i = 0; i < 9; i++) countedShow(h, `earlier-${i}`, VISITOR_A, T0 - 50 * MINUTE + i * MINUTE);
    // The first tab's Join is on its way: the engine has not made its show yet.
    const join = holdPort(h, 8080, isJoin, "hold-first");
    const first = h.request("POST", "/api/v1/shows", { key: "first" });
    await join.reached;
    // A second tab's Join would make the 11th show of the hour. Its Retry-After is the earliest the refusal may end:
    // the first Join is answered within 30 s, and had it made no show the visitor could start again (changed after
    // M6's fourth review; it was 596, when the oldest show leaves the hour).
    const second = await h.request("POST", "/api/v1/shows", { key: "second" });
    expect({ status: second.status, code: (await bodyOf(second)).code, retryAfter: second.headers.get("retry-after") })
      .toEqual({ status: 429, code: "visitor_hourly_limit", retryAfter: "60" });
    // The first tab's own retry (the same key) is let through: the engine makes one show per key.
    expect((await h.request("POST", "/api/v1/shows", { key: "first" })).status).toBe(201);
    join.release();
    const answer = await first;
    expect({ status: answer.status, replayed: answer.headers.get("idempotency-replayed"), shows: visitorShows(h, VISITOR_A) })
      .toEqual({ status: 201, replayed: "true", shows: 10 });
    // With the 10th show counted, the second tab's retry is told when the oldest leaves the hour.
    expect((await h.request("POST", "/api/v1/shows", { key: "second" })).headers.get("retry-after")).toBe("596");
  });

  it("counts a Join as on its way until its show is counted, while the object reads the 201's body", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    for (let i = 0; i < 9; i++) countedShow(h, `earlier-${i}`, VISITOR_A, T0 - 50 * MINUTE + i * MINUTE);
    const body = holdAnswerBody(h, 8080, isJoin);
    const first = h.request("POST", "/api/v1/shows", { key: "first" });
    await body.reached;
    // The engine has made the 10th show; the object has its 201 but has not read the show's id yet.
    const second = await h.request("POST", "/api/v1/shows", { key: "second" });
    expect({ status: second.status, code: (await bodyOf(second)).code })
      .toEqual({ status: 429, code: "visitor_hourly_limit" });
    body.release();
    expect((await first).status).toBe(201);
    expect(visitorShows(h, VISITOR_A)).toBe(10);
  });
});

const reportReads = (h: HostHarness): number =>
  h.engine.managementPaths.filter((path) => path === "/actuator/engine").length;

const readinessProbes = (h: HostHarness): number =>
  h.engine.managementPaths.filter((path) => path === "/actuator/health/readiness").length;

const engineStats = (h: HostHarness): Promise<Response> => h.request("GET", "/api/v1/engine/stats");

const engineShowsOf = (h: HostHarness, visitor: string): number =>
  [...h.engine.shows.values()].filter((show) => show.visitor === visitor).length;

/**
 * Breaks the connection of the Join with `key`, once: "before-engine", before the engine reads it (no show is made);
 * "after-engine", after the engine made the show and answered; "body", in the answer's body, after its status and
 * headers reached the object. In each case the object reads no show id.
 */
function breakJoin(h: HostHarness, key: string, how: "before-engine" | "after-engine" | "body"): void {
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
        if (how === "before-engine") throw new TypeError("connection reset before the engine read the request (test)");
        const answer = await inner.fetch(request);
        await answer.body?.cancel();
        if (how === "after-engine") throw new TypeError("connection reset after the engine answered (test)");
        const body = new ReadableStream<Uint8Array>({
          pull(controller) {
            controller.error(new TypeError("connection reset in the answer's body (test)"));
          },
        });
        return new Response(body, { status: answer.status, headers: answer.headers });
      },
    };
  };
}

/** Holds every Join with `key` before the engine reads it, until the test lets them go; counts those held. */
function holdJoins(h: HostHarness, key: string): { held(): number; release(): void } {
  const original = h.container.getTcpPort.bind(h.container);
  let release: () => void = () => undefined;
  const released = new Promise<void>((resolve) => {
    release = resolve;
  });
  let held = 0;
  h.container.getTcpPort = (port: number) => {
    const inner = original(port);
    if (port !== 8080) return inner;
    return {
      fetch: async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
        const request = new Request(input, init);
        if (request.method !== "POST" || request.headers.get("idempotency-key") !== key) return inner.fetch(request);
        held++;
        await released;
        return inner.fetch(request);
      },
    };
  };
  return { held: () => held, release: () => release() };
}

/** Nine shows of the visitor in the last hour (or `count`), counted by earlier wakes. */
function earlierShows(h: HostHarness, visitor: string, count = 9): void {
  for (let i = 0; i < count; i++) countedShow(h, `earlier-${i}`, visitor, T0 - 50 * MINUTE + i * MINUTE);
}

describe("the engine report's failures, the stats copy and lost answers (M6's third review)", () => {
  // The review's own tests are in ReviewStatsReportFailures.test.ts (a 13 s outage with the view open, its control,
  // five stats requests at once, and a lost 201 then a retry); these cover the rest of the fix.

  it("with the engineer view open, a report outage stops the engine at the alarm's third failed report, as with it closed", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    // Ready, and the show made, at T0 + 4 s: the alarm reads a report at T0 + 4 s + n minutes, a good one at T0 + 64 s.
    // From T0 + 65 s every report fails; the page polls the show, and the engineer view the stats, every 5 s.
    await h.advanceTo(T0 + 65 * SECOND);
    h.engine.reportMode = "throw";
    for (let at = T0 + 65 * SECOND; at <= T0 + 5 * MINUTE; at += 5 * SECOND) {
      await h.advanceTo(at);
      if (!h.container.running) break;
      expect((await state(h, showId)).status).toBe(200);
      expect((await engineStats(h)).status).toBe(200);
    }
    // The alarm's reads at T0 + 124, 184 and 244 s failed, and the third stopped the engine (Section 9), though the
    // view's refreshes failed every 5 s meanwhile. On 177143e they counted too, and the alarm stopped it at T0 + 124 s.
    expect(lastWake(h)).toMatchObject({ stopReason: "reports_failed", endedMs: T0 + 244 * SECOND });
  });

  it("while reports fail, the engineer views read at most one report every 5 s", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    await h.advanceTo(T0 + 65 * SECOND);
    h.engine.reportMode = "throw";
    const before = reportReads(h);
    // Two views, each polling every 5 s, 2.5 s apart, with no alarm between (the next is at T0 + 124 s).
    for (let at = T0 + 70 * SECOND; at <= T0 + 85 * SECOND; at += 2_500) {
      setNow(at);
      expect((await state(h, showId)).status).toBe(200);
      expect((await engineStats(h)).status).toBe(200);
    }
    // Reads at T0 + 70, 75, 80 and 85 s; on 177143e one for each of the 7 polls.
    expect(reportReads(h) - before).toBe(4);
  });

  it("an engineer view that asks while a refresh is on its way waits for it, and reads no report of its own", async () => {
    const h = await hostHarness();
    await startShow(h);
    // Ready at T0 + 4 s; the alarm reads its first report at T0 + 64 s, so until then there is no copy.
    setNow(T0 + 10 * SECOND);
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    const first = engineStats(h);
    await report.reached;
    const second = engineStats(h);
    for (let i = 0; i < 10; i++) await flush();
    report.release();
    const answers = await Promise.all([first, second]);
    // On 177143e the second view read a report of its own; had it not waited for the first's, it would have got
    // engine_asleep (no copy yet).
    expect({ statuses: answers.map((answer) => answer.status), reads: reportReads(h) })
      .toEqual({ statuses: [200, 200], reads: 1 });
  });

  it("counts a Join whose answer was lost against the visitor's hour, so their next Join is refused at 10", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A);
    // The engine makes the visitor's 10th show, and the connection breaks before its 201 reaches the object.
    setNow(T0 + 10 * SECOND);
    breakJoin(h, "lost", "after-engine");
    expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(500);
    // A reload (a new page, a new key) before any report lists that show: on 177143e an 11th show.
    const reload = await h.request("POST", "/api/v1/shows", { key: "reload-1" });
    expect({ status: reload.status, code: (await bodyOf(reload)).code })
      .toEqual({ status: 429, code: "visitor_hourly_limit" });
    // The alarm's next report, asked after the loss, lists the show: it is counted, and the limit holds on it alone.
    await h.advanceTo(T0 + 65 * SECOND);
    expect((await h.request("POST", "/api/v1/shows", { key: "reload-2" })).status).toBe(429);
    // So does a retry with the lost Join's own key now: the object cannot tell which counted show is that key's, and
    // checks the limit before the engine could replay the answer (TASKS.md, "Found in M6", for M10 and M11).
    expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(429);
    expect({ counted: visitorShows(h, VISITOR_A), made: engineShowsOf(h, VISITOR_A) }).toEqual({ counted: 10, made: 1 });
  });

  it("counts a lost Join that made no show only until the next report", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A);
    // The connection breaks before the engine reads the request: no show is made, which the object cannot know.
    setNow(T0 + 10 * SECOND);
    breakJoin(h, "lost", "before-engine");
    expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(500);
    expect((await h.request("POST", "/api/v1/shows", { key: "reload-1" })).status).toBe(429);
    // The alarm's next report, asked after the loss, lists no new show of the visitor: the Join no longer counts.
    await h.advanceTo(T0 + 65 * SECOND);
    expect((await h.request("POST", "/api/v1/shows", { key: "reload-2" })).status).toBe(201);
    expect({ counted: visitorShows(h, VISITOR_A), made: engineShowsOf(h, VISITOR_A) }).toEqual({ counted: 10, made: 1 });
  });

  it("does not take a report asked before a Join's answer was lost as settling that Join", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A);
    // The alarm asks for its report at T0 + 64 s, and the answer, made then, reaches the object late.
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    setNow(T0 + 64 * SECOND);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    // Meanwhile the engine makes the visitor's 10th show, and the connection breaks before its 201 reaches the object.
    breakJoin(h, "lost", "after-engine");
    expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(500);
    report.release();
    await alarm;
    // That report could not list the show: the Join still counts, until a report asked after it.
    expect((await h.request("POST", "/api/v1/shows", { key: "reload-1" })).status).toBe(429);
    await h.advanceTo(T0 + 2 * MINUTE + 5 * SECOND);
    expect((await h.request("POST", "/api/v1/shows", { key: "reload-2" })).status).toBe(429);
    expect({ counted: visitorShows(h, VISITOR_A), made: engineShowsOf(h, VISITOR_A) }).toEqual({ counted: 10, made: 1 });
  });

  it("counts the show that a retry with the same key gets replayed after a lost answer", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A, 8);
    setNow(T0 + 10 * SECOND);
    breakJoin(h, "ninth", "after-engine");
    expect((await h.request("POST", "/api/v1/shows", { key: "ninth" })).status).toBe(500);
    // Try again sends the same key: the engine replays the 201 of the show it made, which is counted now (on 177143e
    // a replay was never counted).
    setNow(T0 + 12 * SECOND);
    const retry = await h.request("POST", "/api/v1/shows", { key: "ninth" });
    expect({ status: retry.status, replayed: retry.headers.get("idempotency-replayed"), counted: visitorShows(h, VISITOR_A) })
      .toEqual({ status: 201, replayed: "true", counted: 9 });
    // The lost Join no longer counts beside it: the 10th show is let through, and the 11th refused.
    expect((await h.request("POST", "/api/v1/shows", { key: "tenth" })).status).toBe(201);
    expect((await h.request("POST", "/api/v1/shows", { key: "eleventh" })).status).toBe(429);
    expect({ counted: visitorShows(h, VISITOR_A), made: engineShowsOf(h, VISITOR_A) }).toEqual({ counted: 10, made: 2 });
  });

  it("no longer counts a lost Join once its container exits", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A);
    setNow(T0 + 10 * SECOND);
    breakJoin(h, "lost", "before-engine");
    expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(500);
    expect((await h.request("POST", "/api/v1/shows", { key: "reload-1" })).status).toBe(429);
    // The container exits: a show the Join may have made ended with it, and the visitor never got it.
    h.container.stopNow(137);
    await flush();
    expect((await bodyOf(await h.request("POST", "/api/v1/shows", { key: "reload-2" }))).code).toBe("engine_waking");
  });

  it("does not go on counting a Join whose container exited while it was on its way", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A);
    const join = holdPort(h, 8080, isJoin, "hold-first");
    const pending = h.request("POST", "/api/v1/shows", { key: "lost" });
    await join.reached;
    h.container.stopNow(137);
    await flush();
    join.release();
    expect((await pending).status).toBe(500);
    // Its wake was closed before its answer was lost: nothing would settle it, and the exit ended any show of it.
    expect((await bodyOf(await h.request("POST", "/api/v1/shows", { key: "reload" }))).code).toBe("engine_waking");
  });

  it("counts a Join whose 201 broke off while its body was read as lost", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A);
    setNow(T0 + 10 * SECOND);
    breakJoin(h, "lost", "body");
    const lost = await h.request("POST", "/api/v1/shows", { key: "lost" });
    expect({ status: lost.status, code: (await bodyOf(lost)).code }).toEqual({ status: 500, code: "internal_error" });
    expect((await h.request("POST", "/api/v1/shows", { key: "reload" })).status).toBe(429);
  });

  it("counts a lost Join as a show running since it was forwarded against the day's 30 minutes", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    // 29 min 30 s of the visitor's shows today, from an earlier wake.
    h.storage.sql.rows("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
      "earlier", VISITOR_A, T0 - 40 * MINUTE, T0 - 10 * MINUTE - 30 * SECOND, T0 - 10 * MINUTE - 30 * SECOND);
    setNow(T0 + 10 * SECOND);
    breakJoin(h, "lost", "after-engine");
    expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(500);
    // 35 s later, before any report: the show the engine made has run that long, so the day's 30 minutes are used.
    setNow(T0 + 45 * SECOND);
    const reload = await h.request("POST", "/api/v1/shows", { key: "reload" });
    expect({ status: reload.status, code: (await bodyOf(reload)).code })
      .toEqual({ status: 429, code: "visitor_daily_limit" });
  });
});

/** A show that plays while the day's 45 minutes run out, at T0 + 11 min; the stop signal does not end the container. */
async function budgetRunsOutWhilePlaying(h: HostHarness): Promise<void> {
  h.container.exitsOnSignal = false;
  // Earlier wakes today: 34 minutes of awake time (2 h 49 min until the budget was lowered on 2026-12-09).
  storeInterval(h, T0 - 4 * HOUR, T0 - 4 * HOUR + 34 * MINUTE);
  const showId = await startShow(h);
  await keepPlaying(h, showId, T0 + 10 * MINUTE + 50 * SECOND, MINUTE);
  expect((await state(h, showId)).status).toBe(200);
}

describe("guards that M6's third review found with no test", () => {
  // Each test fails with its guard alone undone (TASKS.md, "Third review of M6", item 4).

  it("a Join whose wake ended while it waited for readiness is not forwarded to the next wake's engine", async () => {
    // createShow's check of its wake after the wait (added in M6's review).
    const h = await hostHarness();
    expect((await h.request("POST", "/api/v1/shows", { key: "a" })).status).toBe(503);
    setNow(T0 + 3 * SECOND);
    // The visitor's retry asks for readiness; the engine answers ready, and the answer reaches the object only after
    // the container has exited and another visitor's Join has started the next wake.
    const probe = holdPort(h, 8081, isReadiness, "answer-first");
    const pending = h.request("POST", "/api/v1/shows", { key: "a" });
    await probe.reached;
    h.container.stopNow(137);
    await flush();
    expect((await bodyOf(await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B, key: "b" }))).code)
      .toBe("engine_waking");
    expect(wakes(h).map((wake) => wake.endedMs === null)).toEqual([false, true]);
    probe.release();
    const answer = await pending;
    expect({ status: answer.status, code: (await bodyOf(answer)).code,
      forwarded: h.engine.apiRequests.filter((request) => request.headers.get("idempotency-key") === "a").length })
      .toEqual({ status: 503, code: "engine_waking", forwarded: 0 });
  });

  it("counts two Joins with one key on their way as one show of the visitor's hour", async () => {
    // The key de-duplication of Joins on their way (added in M6's second review).
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A, 8);
    // A tab's Join and its retry with the same key are both on their way: the engine makes one show for them.
    const hold = holdJoins(h, "first");
    const first = h.request("POST", "/api/v1/shows", { key: "first" });
    const retry = h.request("POST", "/api/v1/shows", { key: "first" });
    for (let i = 0; i < 20 && hold.held() < 2; i++) await flush();
    expect(hold.held()).toBe(2);
    // Another tab's Join makes the visitor's 10th show of the hour, not an 11th.
    const second = await h.request("POST", "/api/v1/shows", { key: "second" });
    hold.release();
    const answers = await Promise.all([first, retry]);
    expect({ second: second.status, first: answers.map((answer) => answer.status), counted: visitorShows(h, VISITOR_A) })
      .toEqual({ second: 201, first: [201, 201], counted: 10 });
  });

  it("a readiness answer read after its container exited marks neither that wake nor the next one ready", async () => {
    // probe()'s check that its wake is still the open one (from M6's build).
    const h = await hostHarness();
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    setNow(T0 + 3 * SECOND);
    const probe = holdPort(h, 8081, isReadiness, "answer-first");
    const pending = h.request("GET", "/api/v1/status");
    await probe.reached;
    h.container.stopNow(137);
    await flush();
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    probe.release();
    expect((await bodyOf(await pending)).engine).toBe("waking");
    expect({ ready: wakes(h).map((wake) => wake.readyMs), measured: (await status(h)).wakesMeasured,
      logged: logs.filter((line) => line.includes("the engine is ready")) })
      .toEqual({ ready: [null, null], measured: 0, logged: [] });
  });

  it("/engine/stats answers asleep while the engine is being stopped, and asks it for no report", async () => {
    // stats()'s check for a stop in progress (from M6's build).
    const h = await hostHarness();
    await budgetRunsOutWhilePlaying(h);
    await h.advanceTo(T0 + 11 * MINUTE);
    expect({ signals: h.container.signals, running: h.container.running, reason: lastWake(h).stopReason })
      .toEqual({ signals: [15], running: true, reason: "budget" });
    // The copy is 56 s old and a show request came 10 s ago, so a refresh would be due.
    const reads = reportReads(h);
    const answer = await engineStats(h);
    expect({ status: answer.status, code: (await bodyOf(answer)).code, reads: reportReads(h) - reads })
      .toEqual({ status: 503, code: "engine_asleep", reads: 0 });
  });

  it("/engine/stats whose report comes back after a stop began answers asleep", async () => {
    // The same check after the refresh's await (M6's third review).
    const h = await hostHarness();
    await budgetRunsOutWhilePlaying(h);
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    setNow(T0 + 11 * MINUTE - SECOND);
    const pending = engineStats(h);
    await report.reached;
    await h.advanceTo(T0 + 11 * MINUTE);
    expect(h.container.signals).toEqual([15]);
    report.release();
    const answer = await pending;
    expect({ status: answer.status, code: (await bodyOf(answer)).code }).toEqual({ status: 503, code: "engine_asleep" });
  });

  it("/status answers at once while the engine is being stopped, without asking it for readiness", async () => {
    // status()'s skip of the readiness probe during a stop (from M6's build). probe() would mark nothing then, but the
    // probe itself went to the stopping engine, and /status waited for its answer.
    const h = await hostHarness();
    h.container.exitsOnSignal = false;
    h.engine.neverReady = true;
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    await h.advanceTo(T0 + 90 * SECOND);
    expect({ signals: h.container.signals, running: h.container.running, reason: lastWake(h).stopReason })
      .toEqual({ signals: [15], running: true, reason: "wake_timeout" });
    const probes = readinessProbes(h);
    const probe = holdPort(h, 8081, isReadiness, "hold-first");
    let answered = false;
    const pending = h.request("GET", "/api/v1/status").then((answer) => {
      answered = true;
      return answer;
    });
    for (let i = 0; i < 10 && !answered; i++) await flush();
    const atOnce = answered;
    probe.release();
    const answer = await pending;
    expect({ atOnce, probes: readinessProbes(h) - probes, engine: (await bodyOf(answer)).engine })
      .toEqual({ atOnce: true, probes: 0, engine: "restarting" });
  });
});

/** When each engine report was asked for, in seconds after `from` (T0 unless given), from now on. */
function reportTimes(h: HostHarness, from = T0): number[] {
  const times: number[] = [];
  const original = h.container.getTcpPort.bind(h.container);
  h.container.getTcpPort = (port: number) => {
    const inner = original(port);
    if (port !== 8081) return inner;
    return {
      fetch: (input: RequestInfo | URL, init?: RequestInit) => {
        const request = new Request(input, init);
        if (isEngineReport(new URL(request.url))) times.push((Date.now() - from) / SECOND);
        return inner.fetch(request);
      },
    };
  };
  return times;
}

const failedReportCount = (h: HostHarness): unknown =>
  h.storage.sql.rows("SELECT value FROM host_state WHERE key = 'failed_reports'")[0]?.value;

describe("the alarm's failed reports a minute apart, the stats refresh and the limits' Retry-After (M6's fourth review)", () => {
  // The review's own tests are in ReviewIdleAlarmReportFailures.test.ts: a report outage at the alarm that a copy's
  // projected idle stop brought (a wake with no show, and 5 minutes after the last show), each with a show made since
  // that report, and a control. The rules themselves are in host-rules.test.ts.

  it("a report outage across the 45-minute drain's start takes three reads a minute apart; a Join meanwhile meets the drain", async () => {
    // Since the daily budget became 45 minutes (2026-12-09), only a wake across 00:00 UTC lives 45 minutes: this one
    // starts at S, 35 minutes before it.
    const S = MIDNIGHT - 35 * MINUTE;
    const h = await hostHarness();
    setNow(S);
    const showId = await startShow(h);
    // Ready, and the show made, at S + 4 s: the alarm reads a report at S + 4 s + n minutes. The visitor plays on, so
    // neither an idle stop nor the 10-minute rule falls due before S + 50 min.
    await keepPlaying(h, showId, S + 44 * MINUTE);
    const asked = reportTimes(h, S);
    h.engine.reportMode = "throw";
    await h.advanceTo(S + 45 * MINUTE + SECOND);
    // A Join after 45 minutes of uptime begins the drain itself, whenever the alarm runs.
    const join = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B });
    expect({ status: join.status, code: (await bodyOf(join)).code }).toEqual({ status: 503, code: "engine_restarting" });
    await h.advanceTo(S + 50 * MINUTE);
    // Before the fix the drain's start brought the alarm's second read to S + 45:00, and the third, which stopped the
    // engine, to S + 46:00.
    expect({ asked, stop: lastWake(h).stopReason, endedS: ((lastWake(h).endedMs ?? 0) - S) / SECOND })
      .toEqual({ asked: [44 * 60 + 4, 45 * 60 + 4, 46 * 60 + 4], stop: "reports_failed", endedS: 46 * 60 + 4 });
  });

  it("a good report that the engineer view reads starts the alarm's count of failed reports again", async () => {
    // Section 9: a good report, whoever read it, starts the count again (the engine did report).
    const h = await hostHarness();
    await startShow(h);
    h.engine.reportMode = "throw";
    await h.advanceTo(T0 + 124 * SECOND);
    expect(failedReportCount(h)).toBe("2");
    // Between the alarm's reads, the view's refresh gets a good report (there is no copy yet, so it reads at once).
    setNow(T0 + 150 * SECOND);
    h.engine.reportMode = "ok";
    expect((await engineStats(h)).status).toBe(200);
    expect(failedReportCount(h)).toBe("0");
    // The alarm's next read fails: one in a row, not the third.
    h.engine.reportMode = "throw";
    await h.advanceTo(T0 + 185 * SECOND);
    expect({ failed: failedReportCount(h), running: h.container.running, signals: h.container.signals })
      .toEqual({ failed: "1", running: true, signals: [] });
  });

  it("pauses the refreshes after a failed one for that wake only: the next wake's engineer view reads at once", async () => {
    const h = await hostHarness();
    await startShow(h);
    // T0 + 10 s: the view's refresh fails (no copy yet: the alarm's first read is at T0 + 64 s).
    setNow(T0 + 10 * SECOND);
    h.engine.reportMode = "throw";
    expect((await bodyOf(await engineStats(h))).code).toBe("engine_asleep");
    h.engine.reportMode = "ok";
    // The container crashes, and the visitor's next Join wakes the engine again, ready at T0 + 12 s.
    h.container.stopNow(137);
    await flush();
    h.engine.readyAfterMs = SECOND;
    await startShow(h);
    expect(Date.now()).toBe(T0 + 12 * SECOND);
    // 2 s after the first wake's failed read, the new wake's view reads a report of its own.
    const reads = reportReads(h);
    const answer = await engineStats(h);
    expect({ status: answer.status, reads: reportReads(h) - reads }).toEqual({ status: 200, reads: 1 });
  });

  it("counts a refresh that throws as failed: no new read within 5 s of it", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    // The alarm's report at T0 + 64 s makes the copy, and a show request keeps the show active.
    await h.advanceTo(T0 + 69 * SECOND);
    expect((await state(h, showId)).status).toBe(200);
    // At T0 + 70 s the view's refresh reads a report, and the object's storage fails while the answer is on its way.
    setNow(T0 + 70 * SECOND);
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    const pending = engineStats(h);
    await report.reached;
    h.storage.sql.failing(true);
    report.release();
    const broken = await pending;
    h.storage.sql.failing(false);
    expect(broken.status).toBe(500);
    // 2 s later the view asks again: no read, and the copy of T0 + 64 s answers.
    setNow(T0 + 72 * SECOND);
    const reads = reportReads(h);
    const answer = await engineStats(h);
    expect({ status: answer.status, reads: reportReads(h) - reads, ageMs: (await bodyOf(answer)).ageMs })
      .toEqual({ status: 200, reads: 0, ageMs: 8 * SECOND });
  });

  it("tells a visitor refused for a lost Join that made no show to try again within a minute, not in 10", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A);
    // Nine counted shows, the oldest at T0 - 50 min; a Join whose connection breaks before the engine reads it.
    setNow(T0 + 10 * SECOND);
    breakJoin(h, "lost", "before-engine");
    expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(500);
    const refused = await h.request("POST", "/api/v1/shows", { key: "reload-1" });
    const body = await bodyOf(refused);
    // The refusal lasts until the alarm's next report, at T0 + 64 s. Before the fix: 590 s, when the oldest show leaves.
    expect({ status: refused.status, code: body.code, header: refused.headers.get("retry-after"),
      seconds: body.retryAfterSeconds }).toEqual({ status: 429, code: "visitor_hourly_limit", header: "60", seconds: 60 });
    await h.advanceTo(T0 + 70 * SECOND);
    expect((await h.request("POST", "/api/v1/shows", { key: "reload-2" })).status).toBe(201);
  });

  it("tells a visitor whose lost Join did make a show, once a report has counted it, when the hour frees", async () => {
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A);
    setNow(T0 + 10 * SECOND);
    breakJoin(h, "lost", "after-engine");
    expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(500);
    expect((await h.request("POST", "/api/v1/shows", { key: "reload-1" })).headers.get("retry-after")).toBe("60");
    // The report at T0 + 64 s lists the show the engine made: 10 counted, and the oldest leaves the hour at T0 + 10 min.
    await h.advanceTo(T0 + 70 * SECOND);
    const refused = await h.request("POST", "/api/v1/shows", { key: "reload-2" });
    expect({ status: refused.status, header: refused.headers.get("retry-after"), counted: visitorShows(h, VISITOR_A) })
      .toEqual({ status: 429, header: "530", counted: 10 });
  });

  it("tells a visitor refused for the day only by a lost Join to try again within a minute; once its show counts, at 00:00 UTC", async () => {
    // The day's refusal follows the hour's rule. 29 min 30 s of the visitor's shows today, from an earlier wake.
    const tryDay = async (how: "before-engine" | "after-engine") => {
      setNow(T0);
      const h = await hostHarness();
      await startShow(h, VISITOR_B);
      h.storage.sql.rows("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
        "earlier", VISITOR_A, T0 - 40 * MINUTE, T0 - 10 * MINUTE - 30 * SECOND, T0 - 10 * MINUTE - 30 * SECOND);
      setNow(T0 + 10 * SECOND);
      breakJoin(h, "lost", how);
      expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(500);
      // At T0 + 45 s the lost Join, counted as running since T0 + 10 s, uses up the day. Before the fix: 00:00 UTC.
      setNow(T0 + 45 * SECOND);
      const refused = await h.request("POST", "/api/v1/shows", { key: "reload-1" });
      const body = await bodyOf(refused);
      expect({ status: refused.status, code: body.code, header: refused.headers.get("retry-after"),
        reopensAt: body.reopensAt }).toEqual({ status: 429, code: "visitor_daily_limit", header: "60",
        reopensAt: new Date(T0 + 105 * SECOND).toISOString() });
      // The alarm's report at T0 + 64 s settles the lost Join.
      await h.advanceTo(T0 + 70 * SECOND);
      return h.request("POST", "/api/v1/shows", { key: "reload-2" });
    };
    // It made no show: the visitor plays again.
    expect((await tryDay("before-engine")).status).toBe(201);
    // It made a show, which the report counts from T0 + 10 s: with it the counted shows use up the day, until 00:00 UTC.
    const refused = await tryDay("after-engine");
    expect({ status: refused.status, header: refused.headers.get("retry-after"), reopensAt: (await bodyOf(refused)).reopensAt })
      .toEqual({ status: 429, header: String(Math.ceil((MIDNIGHT - (T0 + 70 * SECOND)) / SECOND)), reopensAt: MIDNIGHT_ISO });
  });

  it("counts a Join's show twice while a report lists it and the Join is on its way: stricter by one, retry within a minute", async () => {
    // The corner the second review accepted (TASKS.md, "Second review of M6"; Section 9): the report adds the show, and
    // the Join counts itself until its 201 is read.
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A, 8);
    setNow(T0 + 60 * SECOND);
    const join = holdPort(h, 8080, isJoin, "answer-first");
    const ninth = h.request("POST", "/api/v1/shows", { key: "ninth" });
    await join.reached;
    // The engine has made the visitor's 9th show, and the alarm's report at T0 + 64 s lists it.
    await h.advanceTo(T0 + 65 * SECOND);
    expect(visitorShows(h, VISITOR_A)).toBe(9);
    const refused = await h.request("POST", "/api/v1/shows", { key: "tenth-1" });
    expect({ status: refused.status, header: refused.headers.get("retry-after") }).toEqual({ status: 429, header: "60" });
    join.release();
    expect((await ninth).status).toBe(201);
    expect((await h.request("POST", "/api/v1/shows", { key: "tenth-2" })).status).toBe(201);
    expect(visitorShows(h, VISITOR_A)).toBe(10);
  });

  it("with 10 counted shows and a Join on its way, says when the oldest counted show leaves the hour", async () => {
    // The same corner at the 10th show: once the Join's 201 is read, 10 shows remain, so the refusal may end when the
    // first of them leaves the hour (T0 + 10 min). Before the fix: when the second leaves (T0 + 11 min, 595 s).
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    earlierShows(h, VISITOR_A);
    setNow(T0 + 60 * SECOND);
    const join = holdPort(h, 8080, isJoin, "answer-first");
    const tenth = h.request("POST", "/api/v1/shows", { key: "tenth" });
    await join.reached;
    await h.advanceTo(T0 + 65 * SECOND);
    expect(visitorShows(h, VISITOR_A)).toBe(10);
    const refused = await h.request("POST", "/api/v1/shows", { key: "eleventh-1" });
    expect({ status: refused.status, header: refused.headers.get("retry-after") }).toEqual({ status: 429, header: "535" });
    join.release();
    expect((await tenth).status).toBe(201);
    expect((await h.request("POST", "/api/v1/shows", { key: "eleventh-2" })).headers.get("retry-after")).toBe("535");
  });
});

/** A refusal's status, code, `Retry-After` and `reopensAt`. */
async function refusal(answer: Response): Promise<Record<string, unknown>> {
  const body = await bodyOf(answer);
  return { status: answer.status, code: body.code, header: answer.headers.get("retry-after"), reopensAt: body.reopensAt };
}

const iso = (ms: number): string => new Date(ms).toISOString();

describe("the alarm's reads after a failed report and the day's refusal (M6's fifth review)", () => {
  // The review's own tests are in ReviewPlannedStopAndDayRefusal.test.ts: an alarm planned for the 10-minute rule, which
  // a Join puts off, and a show the engine has ended that the day's refusal counted as running until 00:00 UTC.

  it("an alarm planned for the budget's stop, which 00:00 UTC cancels, reads no report: three failed reads stay a minute apart", async () => {
    // The wake starts 614 s before midnight, with 34 min 26 s of the day used by earlier wakes (2 h 49 min 26 s until the
    // budget was lowered on 2026-12-09), so the budget's 45-minute stop is due at 00:00:20 UTC. Ready, and A's show made, 4 s after the start: the alarm reads a report every minute from then,
    // the 10th at 23:59:50 UTC. A plays on, so neither an idle stop nor the 10-minute rule falls due.
    const start = MIDNIGHT - 614 * SECOND;
    setNow(start);
    const h = await hostHarness();
    storeInterval(h, MIDNIGHT - 5 * HOUR, MIDNIGHT - 5 * HOUR + 34 * MINUTE + 26 * SECOND);
    const showA = await startShow(h);
    expect(Date.now()).toBe(start + 4 * SECOND);
    await h.advanceTo(start + 5 * MINUTE);
    expect((await state(h, showA)).status).toBe(200);
    await h.advanceTo(MIDNIGHT - 12 * SECOND);
    const asked = reportTimes(h);
    // From 23:59:48 to 00:01:25 every report fails. The read at 23:59:50 fails, and the next alarm is the budget stop's.
    h.engine.reportMode = "throw";
    await h.advanceTo(MIDNIGHT - 5 * SECOND);
    expect(h.storage.alarmAt).toBe(MIDNIGHT + 20 * SECOND);
    // 00:00 UTC begins a new day's budget, so at 00:00:20 no stop is due. B joins at 00:00:30: a show made and counted.
    await h.advanceTo(MIDNIGHT + 30 * SECOND);
    const showB = await startShow(h, VISITOR_B);
    await h.advanceTo(MIDNIGHT + 85 * SECOND);
    h.engine.reportMode = "ok";
    await h.advanceTo(MIDNIGHT + 2 * MINUTE);
    const poll = (await state(h, showB, VISITOR_B)).status;
    // A minute apart, the outage covers two reads (23:59:50 and 00:00:50), and the third (00:01:50) is good. Before the
    // fix the alarm of 00:00:20 read a report as well, the third failed read (00:01:20) stopped the engine as
    // reports_failed, and B's poll got 404.
    const fromMidnight = (MIDNIGHT - T0) / SECOND;
    expect({ asked: asked.map((s) => s - fromMidnight), poll, signals: h.container.signals, stop: lastWake(h).stopReason })
      .toEqual({ asked: [-10, 50, 110], poll: 200, signals: [], stop: null });
  });

  it("an alarm sooner than a minute after a failed report still makes a stop that needs no report on time, without a read", async () => {
    // The 10-minute rule falls due at T0 + 605 s (A's last show request at T0 + 5 s), while the engine reports A's show
    // running (D23's wrong report). The read at T0 + 604 s fails; the alarm of T0 + 605 s stops the engine under the
    // 10-minute rule. Before the fix it read a report first (T0 + 604 and 605 s), which counted as a second failure.
    const h = await hostHarness();
    const showId = await startShow(h);
    setNow(T0 + 5 * SECOND);
    expect((await state(h, showId)).status).toBe(200);
    await h.advanceTo(T0 + 600 * SECOND);
    const asked = reportTimes(h);
    h.engine.reportMode = "throw";
    await h.advanceTo(T0 + 700 * SECOND);
    expect({ asked, stop: lastWake(h).stopReason, signals: h.container.signals, endedMs: lastWake(h).endedMs })
      .toEqual({ asked: [604], stop: "no_show_requests", signals: [15], endedMs: T0 + 605 * SECOND });
  });

  it("tells a visitor whose show the last report saw running, and whose known time uses up the day, 00:00 UTC; before it, a minute", async () => {
    // 29 min 30 s of A's shows today, from an earlier wake (07:20 to 07:49:30 UTC); A's show made at T0 + 4 s.
    const h = await hostHarness();
    h.storage.sql.rows("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
      "earlier", VISITOR_A, T0 - 40 * MINUTE, T0 - 10 * MINUTE - 30 * SECOND, T0 - 10 * MINUTE - 30 * SECOND);
    await startShow(h);
    // At T0 + 40 s A taps Play in another tab. Counted 30 min 6 s, with the show as running; known 29 min 30 s, since the
    // engine may have ended the show since its 201: the alarm's next report tells, so a minute at most.
    setNow(T0 + 40 * SECOND);
    const before = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-1" }));
    // The report at T0 + 64 s lists the show running: known 30 min 30 s, so the day is used up until 00:00 UTC (with "a
    // minute" whenever a counted show is open, the visitor would be told a minute again and again).
    await h.advanceTo(T0 + 100 * SECOND);
    const after = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-2" }));
    expect([before, after]).toEqual([
      { status: 429, code: "visitor_daily_limit", header: "60", reopensAt: iso(T0 + 100 * SECOND) },
      { status: 429, code: "visitor_daily_limit", header: String((MIDNIGHT - T0) / SECOND - 100), reopensAt: MIDNIGHT_ISO },
    ]);
  });

  it("keeps the latest moment a show is known to run when two reports' answers arrive out of order", () => {
    // The alarm and the engineer view's refresh may read reports at once; the one asked later can be answered first.
    const store = new HostStore(sqlStorage() as unknown as SqlStorage);
    store.migrate();
    store.countShow("show-1", VISITOR_A, T0 + 4 * SECOND);
    const running = [{ showId: "show-1", visitor: VISITOR_A, runningForMs: 60 * SECOND }];
    // Asked at T0 + 64 s and applied first; then one asked at T0 + 62 s, applied at T0 + 65 s.
    store.applyReportedShows(running, [], T0 + 64 * SECOND, T0 + 64 * SECOND);
    store.applyReportedShows(running, [], T0 + 65 * SECOND, T0 + 62 * SECOND);
    expect({ known: store.visitorKnownShowMsToday(VISITOR_A, T0 + 70 * SECOND),
      counted: store.visitorShowMsToday(VISITOR_A, T0 + 70 * SECOND) })
      .toEqual({ known: 60 * SECOND, counted: 66 * SECOND });
  });

  it("takes a show as known to run until its report was asked for, not until the answer arrived", async () => {
    // 28 min 57 s of A's shows today, from an earlier wake; A's show made at T0 + 4 s.
    const h = await hostHarness();
    h.storage.sql.rows("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
      "earlier", VISITOR_A, T0 - 40 * MINUTE, T0 - 40 * MINUTE + 28 * MINUTE + 57 * SECOND,
      T0 - 40 * MINUTE + 28 * MINUTE + 57 * SECOND);
    const showId = await startShow(h);
    await h.advanceTo(T0 + 63 * SECOND);
    // The alarm asks for its report at T0 + 64 s, and the engine answers at once, A's show running; the answer reaches the
    // object at T0 + 70 s. Meanwhile, at T0 + 65 s, A leaves and the engine ends the show.
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    setNow(T0 + 64 * SECOND);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    setNow(T0 + 65 * SECOND);
    expect((await leave(h, showId)).status).toBe(200);
    setNow(T0 + 70 * SECOND);
    report.release();
    await alarm;
    // At T0 + 75 s: counted 30 min 8 s; known 29 min 57 s, to the report's asking (to its arrival, 30 min 3 s, and the
    // answer would have been 00:00 UTC). The next report (T0 + 130 s) ends the show at T0 + 65 s: 29 min 58 s.
    setNow(T0 + 75 * SECOND);
    const refused = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-1" }));
    await h.advanceTo(T0 + 130 * SECOND);
    const again = await h.request("POST", "/api/v1/shows", { key: "again-2" });
    expect({ refused, again: again.status }).toEqual({
      refused: { status: 429, code: "visitor_daily_limit", header: "60", reopensAt: iso(T0 + 135 * SECOND) }, again: 201,
    });
  });

  it("tells a visitor refused by a lost Join when a counted show leaves the hour, if that is sooner than a minute", async () => {
    // Fourth review's rule, "or sooner if a counted show leaves the hour first", which no test held (fifth review, item 3).
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    // Nine counted shows of A's: the oldest leaves the hour at T0 + 40 s, the others started from T0 - 49 min on.
    countedShow(h, "oldest", VISITOR_A, T0 + 40 * SECOND - HOUR);
    for (let i = 1; i < 9; i++) countedShow(h, `earlier-${i}`, VISITOR_A, T0 - 50 * MINUTE + i * MINUTE);
    setNow(T0 + 10 * SECOND);
    breakJoin(h, "lost", "before-engine");
    expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(500);
    // At T0 + 30 s the 9 shows and the lost Join make 10. The report that settles the lost Join comes at T0 + 64 s; the
    // oldest show leaves the hour 10 s from now, and then the visitor may start again.
    setNow(T0 + 30 * SECOND);
    const refused = await refusal(await h.request("POST", "/api/v1/shows", { key: "reload-1" }));
    setNow(T0 + 40 * SECOND);
    const again = await h.request("POST", "/api/v1/shows", { key: "reload-2" });
    expect({ refused, again: again.status }).toEqual({
      refused: { status: 429, code: "visitor_hourly_limit", header: "10", reopensAt: undefined }, again: 201,
    });
  });

  it("tells a visitor refused for the day by a lost Join less than a minute before 00:00 UTC to come back at 00:00 UTC", async () => {
    // Fourth review's day rule, "a minute at most" capped at 00:00 UTC, which no test held (fifth review, item 3).
    setNow(MIDNIGHT - 2 * MINUTE);
    const h = await hostHarness();
    await startShow(h, VISITOR_B);
    // 29 min 40 s of A's shows today, from an earlier wake. The alarm reads reports at 23:59:04 and 00:00:04 UTC.
    h.storage.sql.rows("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
      "earlier", VISITOR_A, MIDNIGHT - 3 * HOUR, MIDNIGHT - 3 * HOUR + 29 * MINUTE + 40 * SECOND,
      MIDNIGHT - 3 * HOUR + 29 * MINUTE + 40 * SECOND);
    await h.advanceTo(MIDNIGHT - 50 * SECOND);
    breakJoin(h, "lost", "before-engine");
    expect((await h.request("POST", "/api/v1/shows", { key: "lost" })).status).toBe(500);
    // At 23:59:40 the lost Join, counted as running since 23:59:10, makes 30 min 10 s; known 29 min 40 s. The refusal may
    // end at the next report, but no later than 00:00 UTC, when the day's count starts again.
    setNow(MIDNIGHT - 20 * SECOND);
    const refused = await refusal(await h.request("POST", "/api/v1/shows", { key: "reload-1" }));
    setNow(MIDNIGHT);
    const again = await h.request("POST", "/api/v1/shows", { key: "reload-2" });
    expect({ refused, again: again.status }).toEqual({
      refused: { status: 429, code: "visitor_daily_limit", header: "20", reopensAt: MIDNIGHT_ISO }, again: 201,
    });
  });
});

/** A's shows today from an earlier wake: one show of `ms`, from 07:20 UTC, ended (an end no report moves). */
function earlierShowTime(h: HostHarness, ms: number): void {
  h.storage.sql.rows("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
    "earlier", VISITOR_A, T0 - 40 * MINUTE, T0 - 40 * MINUTE + ms, T0 - 40 * MINUTE + ms);
}

describe("the day's known show time from the askings of reports, never an answer's arrival (M6's sixth review)", () => {
  // The review's own tests are in ReviewKnownTimeFromArrival.test.ts: an ended show's end from a slow answer, and a show
  // first learned from the ended list that a stale report re-opened, each counted as known and then taken back.
  afterEach(() => vi.unstubAllGlobals());

  const known = (store: HostStore, at: number): number => store.visitorKnownShowMsToday(VISITOR_A, at);

  const newStore = (): HostStore => {
    const store = new HostStore(sqlStorage() as unknown as SqlStorage);
    store.migrate();
    return store;
  };

  it("knows an ended show to run until the asking less endedForMs, and until its end once a later report pins it", async () => {
    // 29 min 5 s of A's shows today; A's show made and counted at T0 + 4 s, and ended by the engine at T0 + 60 s (A
    // leaves): 30 min 1 s in truth.
    const h = await hostHarness();
    earlierShowTime(h, 29 * MINUTE + 5 * SECOND);
    const showId = await startShow(h);
    setNow(T0 + 60 * SECOND);
    expect((await leave(h, showId)).status).toBe(200);
    await h.advanceTo(T0 + 63 * SECOND);
    expect(h.storage.alarmAt).toBe(T0 + 64 * SECOND);
    // The alarm asks for its report at T0 + 64 s; the engine gets the request at T0 + 66 s and answers at once: the show
    // ended 6 s ago. The object has its end exactly (T0 + 60 s), but knows only that it ran until T0 + 58 s: from the
    // answer alone, the engine may have answered at T0 + 64 s, with the show ended at T0 + 58 s.
    const report = holdPort(h, 8081, isEngineReport, "hold-first");
    setNow(T0 + 64 * SECOND);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    setNow(T0 + 66 * SECOND);
    report.release();
    await alarm;
    // At T0 + 70 s, counted 30 min 1 s; known 29 min 59 s: a minute at most (before the fix, 00:00 UTC from the end
    // counted in full, which was true here only because this answer came back at once).
    setNow(T0 + 70 * SECOND);
    const first = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-1" }));
    // The next report (T0 + 126 s), answered at once, shows the show ran until T0 + 60 s: known 30 min 1 s, 00:00 UTC.
    await h.advanceTo(T0 + 130 * SECOND);
    const second = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-2" }));
    expect([first, second]).toEqual([
      { status: 429, code: "visitor_daily_limit", header: "60", reopensAt: iso(T0 + 130 * SECOND) },
      { status: 429, code: "visitor_daily_limit", header: String((MIDNIGHT - T0) / SECOND - 130), reopensAt: MIDNIGHT_ISO },
    ]);
  });

  it("counts in full a show its container's exit ended: 00:00 UTC, and again after another container's first report", async () => {
    // 28 min 57 s of A's shows today; A's show made at T0 + 4 s, and listed running by the report asked at T0 + 64 s.
    const h = await hostHarness();
    earlierShowTime(h, 28 * MINUTE + 57 * SECOND);
    const showId = await startShow(h);
    await h.advanceTo(T0 + 65 * SECOND);
    expect((await state(h, showId)).status).toBe(200);
    // The container crashes at T0 + 70 s, and the exit ends A's show: 30 min 3 s counted. From the reports alone the show
    // is known to run until T0 + 64 s (29 min 57 s), but no report gives it another end: the exit's end counts in full.
    setNow(T0 + 70 * SECOND);
    h.container.stopNow(137);
    await flush();
    const first = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-1" }));
    // B wakes a new container at T0 + 100 s, whose first report (T0 + 164 s) knows nothing of A's show.
    await h.advanceTo(T0 + 100 * SECOND);
    await startShow(h, VISITOR_B);
    await h.advanceTo(T0 + 170 * SECOND);
    const second = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-2" }));
    expect([first, second]).toEqual([
      { status: 429, code: "visitor_daily_limit", header: String((MIDNIGHT - T0) / SECOND - 70), reopensAt: MIDNIGHT_ISO },
      { status: 429, code: "visitor_daily_limit", header: String((MIDNIGHT - T0) / SECOND - 170), reopensAt: MIDNIGHT_ISO },
    ]);
  });

  it("counts an ended show's end in full once its container exits: a minute before, 00:00 UTC after", async () => {
    // 29 min 3 s of A's shows today; A's show made and counted at T0 + 4 s, and ended by the engine at T0 + 60 s (A
    // leaves).
    const h = await hostHarness();
    earlierShowTime(h, 29 * MINUTE + 3 * SECOND);
    const showId = await startShow(h);
    setNow(T0 + 60 * SECOND);
    expect((await leave(h, showId)).status).toBe(200);
    await h.advanceTo(T0 + 63 * SECOND);
    // The alarm asks for its report at T0 + 64 s and the engine answers at once (the show ended 4 s ago), but the answer
    // arrives at T0 + 66 s: the object ends the show at T0 + 62 s (30 min 1 s counted), and knows it ran until T0 + 60 s.
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    setNow(T0 + 64 * SECOND);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    setNow(T0 + 66 * SECOND);
    report.release();
    await alarm;
    // At T0 + 70 s a report that comes back sooner may still move the end: a minute at most.
    setNow(T0 + 70 * SECOND);
    const first = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-1" }));
    // The container crashes at T0 + 75 s. No report of it is read any more, so the end counts in full: 00:00 UTC (a first
    // draft of the sixth review's fix gave a minute again, at each try for the rest of the day).
    setNow(T0 + 75 * SECOND);
    h.container.stopNow(137);
    await flush();
    const second = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-2" }));
    expect([first, second]).toEqual([
      { status: 429, code: "visitor_daily_limit", header: "60", reopensAt: iso(T0 + 130 * SECOND) },
      { status: 429, code: "visitor_daily_limit", header: String((MIDNIGHT - T0) / SECOND - 75), reopensAt: MIDNIGHT_ISO },
    ]);
  });

  it("keeps the end a stop gave a show when, in development, the next wake's report gives an earlier one", async () => {
    // In development the engine runs on through a stop the object believes in, so the next wake's report can still list
    // a show the stop ended. That end counts in full as known, as in production (no report of another container lists the
    // show), so no report may move it.
    const h = await hostHarness({ transport: "http" });
    earlierShowTime(h, 28 * MINUTE);
    const showId = await startShow(h);
    expect(Date.now()).toBe(T0);
    // A leaves at T0 + 30 s; the engine ends the show then. Its reports fail from T0 + 60 s: the third failed read, at
    // T0 + 180 s, stops the engine, and the stop ends A's show (the object never learnt of its end).
    setNow(T0 + 30 * SECOND);
    expect((await leave(h, showId)).status).toBe(200);
    h.engine.reportMode = "throw";
    await h.advanceTo(T0 + 185 * SECOND);
    expect(lastWake(h)).toMatchObject({ stopReason: "reports_failed", endedMs: T0 + 180 * SECOND });
    // 31 min 0 s counted and known: 00:00 UTC.
    const before = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-1" }));
    // B wakes the engine at T0 + 200 s. Its first report (T0 + 260 s) lists A's show among the ended shows, ended at
    // T0 + 30 s. Before the fix it moved the show's end there: 28 min 30 s, and A's next Join got 201.
    h.engine.reportMode = "ok";
    await h.advanceTo(T0 + 200 * SECOND);
    await startShow(h, VISITOR_B);
    await h.advanceTo(T0 + 270 * SECOND);
    const after = await refusal(await h.request("POST", "/api/v1/shows", { key: "again-2" }));
    const ended = h.storage.sql.rows("SELECT ended_ms FROM visitor_shows WHERE show_id = ?", showId)[0]?.ended_ms;
    expect({ before, after, ended }).toEqual({
      before: { status: 429, code: "visitor_daily_limit", header: String((MIDNIGHT - T0) / SECOND - 185), reopensAt: MIDNIGHT_ISO },
      after: { status: 429, code: "visitor_daily_limit", header: String((MIDNIGHT - T0) / SECOND - 270), reopensAt: MIDNIGHT_ISO },
      ended: T0 + 180 * SECOND,
    });
  });

  it("keeps the end of a show no report lists any more, against a report answered before that one and read after it", () => {
    const store = newStore();
    store.countShow("show-1", VISITOR_A, T0 + 4 * SECOND);
    store.applyReportedShows([{ showId: "show-1", visitor: VISITOR_A, runningForMs: 56 * SECOND }], [],
      T0 + 60 * SECOND, T0 + 60 * SECOND);
    // The show ends at T0 + 61 s, and no report is read for 10 minutes (while awake the alarm reads one a minute, so only
    // if it did not run). One asked at T0 + 662 s and read at T0 + 663 s no longer lists it: the show ends then.
    store.applyReportedShows([], [], T0 + 663 * SECOND, T0 + 662 * SECOND);
    const at = (ms: number) => ({ known: known(store, ms), counted: store.visitorShowMsToday(VISITOR_A, ms) });
    const first = at(T0 + 663.5 * SECOND);
    // One asked at T0 + 660.5 s, answered then (the show had ended 599.5 s before, inside the engine's 10 minutes), and
    // read at T0 + 664 s. Before the fix it moved the end to T0 + 64.5 s and took back 598.5 s of known time.
    store.applyReportedShows([], [{ showId: "show-1", visitor: VISITOR_A, ranForMs: 57 * SECOND, endedForMs: 599.5 * SECOND }],
      T0 + 664 * SECOND, T0 + 660.5 * SECOND);
    expect({ first, later: at(T0 + 665 * SECOND) }).toEqual({
      first: { known: 659 * SECOND, counted: 659 * SECOND }, later: { known: 659 * SECOND, counted: 659 * SECOND },
    });
  });

  it("keeps the known time of a show no report lists any more when a report answered before its end re-opens it", () => {
    // An engine that lists no ended shows (one from before M6's review, during a deploy).
    const store = newStore();
    store.countShow("show-1", VISITOR_A, T0 + 4 * SECOND);
    store.applyReportedShows([{ showId: "show-1", visitor: VISITOR_A, runningForMs: 56 * SECOND }], null,
      T0 + 60 * SECOND, T0 + 60 * SECOND);
    // The show ends at T0 + 119.5 s. The report asked at T0 + 120 s and read at T0 + 120.5 s no longer lists it.
    store.applyReportedShows([], null, T0 + 120.5 * SECOND, T0 + 120 * SECOND);
    const first = known(store, T0 + 121 * SECOND);
    // One asked at T0 + 119 s, answered then with the show running, read at T0 + 121.5 s: the show runs again until the
    // next report. Before the fix it was known to run only until T0 + 119 s then: 1.5 s taken back.
    store.applyReportedShows([{ showId: "show-1", visitor: VISITOR_A, runningForMs: 115 * SECOND }], null,
      T0 + 121.5 * SECOND, T0 + 119 * SECOND);
    const reopened = known(store, T0 + 122 * SECOND);
    // The next report (T0 + 180 s) no longer lists it: it ends then.
    store.applyReportedShows([], null, T0 + 180 * SECOND, T0 + 180 * SECOND);
    expect({ first, reopened, later: known(store, T0 + 181 * SECOND) })
      .toEqual({ first: 116.5 * SECOND, reopened: 116.5 * SECOND, later: 176 * SECOND });
  });

  it("counts an ended show's end in full once a report asked after that end no longer lists the show, and not before", () => {
    const store = newStore();
    store.countShow("show-1", VISITOR_A, T0 + 4 * SECOND);
    // Asked at T0 + 64 s, answered at once (the show ended 4 s ago, after 56 s), read at T0 + 66 s: the show ended at
    // T0 + 62 s by the answer, and is known to run until T0 + 60 s.
    store.applyReportedShows([], [{ showId: "show-1", visitor: VISITOR_A, ranForMs: 56 * SECOND, endedForMs: 4 * SECOND }],
      T0 + 66 * SECOND, T0 + 64 * SECOND);
    const at = (ms: number) => ({ known: known(store, ms), counted: store.visitorShowMsToday(VISITOR_A, ms) });
    const first = at(T0 + 67 * SECOND);
    // A stats report asked at T0 + 3 s, before the show existed, and read now, lists no show: that says nothing of its end.
    store.applyReportedShows([], [], T0 + 68 * SECOND, T0 + 3 * SECOND);
    const stale = at(T0 + 69 * SECOND);
    // The engine lists a show for 10 minutes after its end: the report asked at T0 + 670 s no longer lists it, and no
    // later report moves its end.
    store.applyReportedShows([], [], T0 + 671 * SECOND, T0 + 670 * SECOND);
    expect({ first, stale, forgotten: at(T0 + 672 * SECOND) }).toEqual({
      first: { known: 56 * SECOND, counted: 58 * SECOND },
      stale: { known: 56 * SECOND, counted: 58 * SECOND },
      forgotten: { known: 58 * SECOND, counted: 58 * SECOND },
    });
  });
});
