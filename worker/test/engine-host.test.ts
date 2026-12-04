// EngineHost, the one Durable Object (Section 9; D22 to D25), on a fake container over a fake engine and on
// real SQLite: waking for a show, each stop rule as the alarm meets it, the alarm's own guarantees, the
// daily budget with no alarm running, the rollover at 00:00 UTC, the uptime and deploy drains, the visitor
// limits, the show-less wake cap, the stats copy, what reaches the engine, and (since M6's review) a show
// created while the alarm decides a stop.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  HOUR, MINUTE, SECOND, T0, VISITOR_A, VISITOR_B, flush, holdPort, hostHarness, hostNamespace, isEngineReport, isJoin,
  isReadiness, setNow, workerHarness, type HostHarness,
} from "./support/fakes";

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
      budget: { usedTodayMs: 0, closesAtMs: 2 * HOUR + 50 * MINUTE, stopsAtMs: 3 * HOUR },
      limits: { showsPerHourPerVisitor: 10, showMinutesPerDayPerVisitor: 30, sleepsAfterLastShowMs: 5 * MINUTE,
        awakeHoursPerDay: 3 },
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
      latestWakeAt: new Date(T0).toISOString() });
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

describe("the daily budget (D24), from the stored intervals", () => {
  it("with no alarm running, closes the box office at 2 h 50 min and stops the engine at 3 h", async () => {
    const h = await hostHarness();
    storeInterval(h, T0 - 5 * HOUR, T0 - 2 * HOUR - 20 * MINUTE);
    h.engine.stuck = true;
    const showId = await startShow(h);
    // 2 h 40 min stored, and awake since T0. From here no alarm runs: only requests.
    setNow(T0 + 10 * MINUTE - 1);
    expect((await status(h)).boxOffice).toBe("open");
    setNow(T0 + 10 * MINUTE);
    expect(await status(h)).toMatchObject({ engine: "ready", boxOffice: "closed", reopensAt: MIDNIGHT_ISO,
      budget: { usedTodayMs: 2 * HOUR + 50 * MINUTE } });
    const refused = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B });
    expect(refused.status).toBe(503);
    expect(refused.headers.get("retry-after")).toBe(String((MIDNIGHT - T0 - 10 * MINUTE) / SECOND));
    expect(await bodyOf(refused)).toMatchObject({ code: "closed_for_today", reopensAt: MIDNIGHT_ISO });
    const wake = await h.request("POST", "/api/v1/wake");
    expect(wake.status).toBe(503);
    expect(await bodyOf(wake)).toMatchObject({ code: "closed_for_today" });
    // The show already running goes on until 3 h.
    setNow(T0 + 20 * MINUTE - 1);
    expect((await state(h, showId)).status).toBe(200);
    expect(h.container.running).toBe(true);
    setNow(T0 + 20 * MINUTE);
    const stopped = await state(h, showId);
    expect(stopped.status).toBe(503);
    expect(await bodyOf(stopped)).toMatchObject({ code: "closed_for_today" });
    expect(h.container.signals).toEqual([15]);
    expect(lastWake(h)).toMatchObject({ stopReason: "budget", endedMs: T0 + 20 * MINUTE });
    expect(await status(h)).toMatchObject({ engine: "asleep", boxOffice: "closed", budget: { usedTodayMs: 3 * HOUR } });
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
  it("drains at 45 minutes of uptime: no new shows, the running show goes on, and the engine stops when it ends", async () => {
    const h = await hostHarness();
    const showId = await startShow(h);
    await keepPlaying(h, showId, T0 + 45 * MINUTE - SECOND);
    expect((await status(h)).engine).toBe("ready");
    await h.advanceTo(T0 + 45 * MINUTE);
    expect((await status(h)).engine).toBe("restarting");
    const refused = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B });
    expect(refused.status).toBe(503);
    expect(refused.headers.get("retry-after")).toBe("10");
    expect(await bodyOf(refused)).toMatchObject({ code: "engine_restarting" });
    const wake = await h.request("POST", "/api/v1/wake");
    expect(wake.status).toBe(200);
    expect(await wake.json()).toEqual({ engine: "restarting", prewake: false });
    expect((await state(h, showId)).status).toBe(200);
    await h.advanceTo(T0 + 50 * MINUTE);
    expect(h.container.running).toBe(true);
    expect((await leave(h, showId)).status).toBe(200);
    await h.advanceTo(T0 + 52 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "drained", endedMs: T0 + 51 * MINUTE });
    const next = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B });
    expect(await bodyOf(next)).toMatchObject({ code: "engine_waking" });
    expect(h.container.starts).toHaveLength(2);
  });

  it("stops a drain 30 minutes after it began, even with a show still running", async () => {
    const h = await hostHarness();
    h.engine.stuck = true;
    const showId = await startShow(h);
    await keepPlaying(h, showId, T0 + 74 * MINUTE);
    expect(h.container.running).toBe(true);
    await h.advanceTo(T0 + 80 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "drained", endedMs: T0 + 75 * MINUTE });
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
    await h.advanceTo(T0 + 3 * MINUTE);
    expect(lastWake(h).stopReason).toBe("drained");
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
    h.engine.endShow(showId, Date.now());
    await h.advanceTo(T0 + 3 * MINUTE);
    expect(lastWake(h).stopReason).toBe("drained");
  });

  it("stops a drained engine a minute after the last show ended, so the page's next poll still gets the result", async () => {
    // M6's review, minor 5: the drain stopped the engine at the first alarm whose report showed no show running,
    // so an alarm between a show's end and the page's next poll (every second) lost the show's result (404).
    const h = await hostHarness();
    // Created at T0 + 4 s, when the engine is ready: the show ends by itself at T0 + 46 min 34 s.
    h.engine.showMs = 46 * MINUTE + 30 * SECOND;
    const end = T0 + 4 * SECOND + 46 * MINUTE + 30 * SECOND;
    const showId = await startShow(h);
    await keepPlaying(h, showId, T0 + 46 * MINUTE);
    expect((await status(h)).engine).toBe("restarting");
    // An alarm a second after the show's end, before the page polls again.
    setNow(end + SECOND);
    h.storage.alarmAt = null;
    await h.host.alarm();
    expect(h.container.signals).toEqual([]);
    const last = await state(h, showId);
    expect(last.status).toBe(200);
    expect(await bodyOf(last)).toMatchObject({ phase: "ended" });
    expect(h.storage.alarmAt).toBe(end + MINUTE);
    await h.advanceTo(end + 5 * MINUTE);
    expect(lastWake(h)).toMatchObject({ stopReason: "drained", endedMs: end + MINUTE });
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
  it("allows 10 shows an hour per visitor; a replay is not counted; the 11th waits for the hour", async () => {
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
    // The same request again (a retry after a lost answer): the engine replays it, and it is not counted.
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
    const h = await hostHarness();
    for (let i = 0; i < 20; i++) {
      const answer = await h.request("POST", "/api/v1/wake");
      expect(answer.status, `wake ${i + 1}`).toBe(202);
      await h.advanceTo(Date.now() + 3 * MINUTE);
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
