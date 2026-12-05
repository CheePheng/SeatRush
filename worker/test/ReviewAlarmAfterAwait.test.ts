// Review of M6 after its fix (verify:M6-again-1, 2026-12-05). The fix made a Join look again after its awaits and
// made the alarm take nothing about idleness from a report a Join overlapped. But the alarm itself also decides
// after awaits, from what it read before them: tick() keeps the wake row it read at its start (and, while waking,
// the time it started), awaits the readiness probe or the engine report (the input gate is open during a fetch to
// the container), and then decides and stops on that old row. Meanwhile a request can mark the wake ready, or the
// container can exit and monitor() close the wake (closeWake clears the wake's state, `stopping` and the last
// show request included). These tests run those interleavings in a set order with the fakes' holdPort:
//
// 1. A Join whose own probe finds the engine ready while the alarm's probe (sent a moment earlier, not ready)
//    waits: the Join gets its 201, then the alarm stops the ready engine as "not ready 90 s after the start"
//    (wake_timeout, decided on its stale row), and the visitor's first poll gets 404 show_not_found. Section 4,
//    Wake ("a wake that is not ready after 90 s is stopped"), Section 9 and M6's review item 1.
// 2. An engine report answered before the container's exit and read after it re-opens the visitor's show that
//    the exit had ended (applyReportedShows sets ended_ms back to NULL), so the show counts as running for good:
//    31 minutes later the visitor gets 429 visitor_daily_limit, as in M6's review item 3 (a 201 read after the
//    exit), which the fix closed for the 201 only. D25, "exact" in Section 10.
// 3. to 5. A stop decided after the container exited during the alarm's wait (wake_timeout on the stale row while
//    waking; "no request for a show for 10 minutes" once ready, the last show request having been cleared with
//    the wake, whether the report was answered before the exit or failed with it) writes `stopping` after
//    closeWake cleared it, with no wake open. createShow checks `stopping` before it would start a container, so
//    every Join is answered 503 engine_restarting while /status says asleep, until something else (a POST /wake
//    that starts a container) clears it; and the crashed wake is recorded as stopped by that rule.
// 6. POST /wake whose probe was answered ready, but which lands after the alarm stopped the wake for its 90 s,
//    answers 200 { engine: "ready", prewake: true } for an engine that is stopping; Section 5 ("As built in M6")
//    says 200 { engine: "restarting", prewake: false } while stopping. The fix guarded the probe's write, not its
//    answer.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  MINUTE, SECOND, T0, VISITOR_A, VISITOR_B, flush, holdPort, hostHarness, isEngineReport, isReadiness, setNow,
  type HostHarness,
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

async function bodyOf(response: Response): Promise<Record<string, unknown>> {
  return (await response.json()) as Record<string, unknown>;
}

function lastStopReason(h: HostHarness): unknown {
  return h.storage.sql.rows("SELECT stop_reason FROM wakes ORDER BY id DESC LIMIT 1")[0]?.stop_reason ?? null;
}

function openShows(h: HostHarness): unknown {
  return h.storage.sql.rows("SELECT COUNT(*) AS n FROM visitor_shows WHERE ended_ms IS NULL")[0]?.n;
}

/** POST /shows until the engine is ready and makes the show (the game's retry on engine_waking). */
async function startShow(h: HostHarness, key: string): Promise<string> {
  let answer = await h.request("POST", "/api/v1/shows", { key });
  for (let tries = 0; answer.status === 503 && tries < 60; tries++) {
    await h.advanceTo(Date.now() + 2 * SECOND);
    answer = await h.request("POST", "/api/v1/shows", { key });
  }
  expect(answer.status).toBe(201);
  return String((await bodyOf(answer)).showId);
}

describe("review of M6 after its fix: the alarm decides on what it read before its awaits", () => {
  it("does not stop as not ready a wake that a Join found ready while the alarm's own probe waited", async () => {
    const h = await hostHarness();
    // A graceful shutdown (Spring Boot 4.2's default): the engine finishes what it has after SIGTERM.
    h.container.exitsOnSignal = false;
    // A slow wake: the engine is ready 90 s after the start call.
    h.engine.readyAfterMs = 90 * SECOND;
    expect((await h.request("POST", "/api/v1/shows", { key: "join-1" })).status).toBe(503);
    await h.advanceTo(T0 + 90 * SECOND - 1);
    expect(h.storage.alarmAt).toBe(T0 + 90 * SECOND);

    // The alarm's probe goes out at 90 s, a moment before readiness turns UP; its answer (not ready) lands late.
    const alarmProbe = holdPort(h, 8081, isReadiness, "hold-first");
    setNow(T0 + 90 * SECOND);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await alarmProbe.reached;
    // Meanwhile the visitor's retry (same key) probes, finds the engine ready, and the engine makes the show.
    const created = await h.request("POST", "/api/v1/shows", { key: "join-1" });
    expect(created.status).toBe(201);
    const showId = String((await bodyOf(created)).showId);
    expect(h.storage.sql.rows("SELECT ready_ms FROM wakes")).toEqual([{ ready_ms: T0 + 90 * SECOND }]);
    // The alarm's own answer: not ready (it was sent before the switch).
    h.engine.neverReady = true;
    alarmProbe.release();
    await alarm;
    await flush();

    const poll = await h.request("GET", `/api/v1/shows/${showId}/state?since=0`);
    expect({ poll: poll.status, signals: h.container.signals, stopReason: lastStopReason(h) })
      .toEqual({ poll: 200, signals: [], stopReason: null });
  });

  it("does not re-open a show that the container's exit ended, from a report answered before the exit", async () => {
    const h = await hostHarness();
    await startShow(h, "join-1");
    // Created at T0 + 4 s (ready then); the alarm reads its next report at T0 + 64 s.
    await h.advanceTo(T0 + 64 * SECOND - 1);
    expect(h.storage.alarmAt).toBe(T0 + 64 * SECOND);
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    setNow(T0 + 64 * SECOND);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    // The engine answered (the show running); the container is killed (out of memory) before the answer lands.
    setNow(T0 + 64 * SECOND + 100);
    h.container.stopNow(137);
    await flush();
    expect(openShows(h)).toBe(0);
    report.release();
    await alarm;
    await flush();
    const afterReport = openShows(h);

    // Nobody wakes the engine for half an hour; then the same visitor comes back to play.
    setNow(T0 + 32 * MINUTE);
    const again = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_A, key: "join-2" });
    expect({ openAfterReport: afterReport, status: again.status, code: (await bodyOf(again)).code })
      .toEqual({ openAfterReport: 0, status: 503, code: "engine_waking" });
  });

  it("a wake-timeout stop decided after the container crashed during the alarm's probe leaves no stop behind", async () => {
    const h = await hostHarness();
    h.engine.neverReady = true;
    expect((await h.request("POST", "/api/v1/shows", { key: "join-1" })).status).toBe(503);
    await h.advanceTo(T0 + 90 * SECOND - 1);
    expect(h.storage.alarmAt).toBe(T0 + 90 * SECOND);
    const probe = holdPort(h, 8081, isReadiness, "hold-first");
    setNow(T0 + 90 * SECOND);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await probe.reached;
    // The container crashes while the alarm waits for its readiness answer; monitor() closes the wake.
    h.container.stopNow(1);
    await flush();
    expect(h.storage.sql.rows("SELECT COUNT(*) AS n FROM wakes WHERE ended_ms IS NULL")).toEqual([{ n: 0 }]);
    probe.release();
    await alarm;
    await flush();
    await h.advanceTo(T0 + 2 * MINUTE);

    // Another visitor taps Join a few minutes later, and again later still: each should start a new wake.
    setNow(T0 + 5 * MINUTE);
    const status = await bodyOf(await h.request("GET", "/api/v1/status"));
    const first = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B, key: "join-b" });
    const firstCode = (await bodyOf(first)).code;
    expect({ status: status.engine, join: first.status, code: firstCode, starts: h.container.starts.length })
      .toEqual({ status: "asleep", join: 503, code: "engine_waking", starts: 2 });
  });

  it("a 10-minute stop decided after the container exited during the alarm's report leaves no stop behind", async () => {
    const h = await hostHarness();
    const showId = await startShow(h, "join-1");
    // The visitor plays on (a show request every 5 minutes); the alarm reads a report every minute.
    for (let at = T0 + 5 * MINUTE; at <= T0 + 10 * MINUTE; at += 5 * MINUTE) {
      await h.advanceTo(at);
      expect((await h.request("GET", `/api/v1/shows/${showId}/state?since=0`)).status).toBe(200);
    }
    await h.advanceTo(T0 + 12 * MINUTE);
    const due = h.storage.alarmAt ?? 0;
    expect(due).toBeGreaterThan(T0 + 12 * MINUTE);
    const report = holdPort(h, 8081, isEngineReport, "answer-first");
    setNow(due);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    // The container is killed while the report's answer is on its way; monitor() closes the wake and its state.
    h.container.stopNow(137);
    await flush();
    report.release();
    await alarm;
    await flush();
    await h.advanceTo(due + MINUTE);

    setNow(due + 5 * MINUTE);
    const status = await bodyOf(await h.request("GET", "/api/v1/status"));
    const join = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B, key: "join-b" });
    const code = (await bodyOf(join)).code;
    expect({ status: status.engine, join: join.status, code, starts: h.container.starts.length })
      .toEqual({ status: "asleep", join: 503, code: "engine_waking", starts: 2 });
  });

  it("the same when the report fails because the container died while the alarm asked for it", async () => {
    const h = await hostHarness();
    const showId = await startShow(h, "join-1");
    for (let at = T0 + 5 * MINUTE; at <= T0 + 10 * MINUTE; at += 5 * MINUTE) {
      await h.advanceTo(at);
      expect((await h.request("GET", `/api/v1/shows/${showId}/state?since=0`)).status).toBe(200);
    }
    await h.advanceTo(T0 + 12 * MINUTE);
    const due = h.storage.alarmAt ?? 0;
    // The report's request reaches the engine only after the container has died: the fetch fails.
    const report = holdPort(h, 8081, isEngineReport, "hold-first");
    setNow(due);
    h.storage.alarmAt = null;
    const alarm = h.host.alarm();
    await report.reached;
    h.container.stopNow(137);
    await flush();
    report.release();
    await alarm;
    await flush();
    await h.advanceTo(due + MINUTE);

    setNow(due + 5 * MINUTE);
    const join = await h.request("POST", "/api/v1/shows", { visitor: VISITOR_B, key: "join-b" });
    const code = (await bodyOf(join)).code;
    expect({ join: join.status, code, starts: h.container.starts.length, stopReason: lastStopReason(h) })
      .toEqual({ join: 503, code: "engine_waking", starts: 2, stopReason: null });
  });

  it("POST /wake does not answer ready for a wake the alarm stopped while its probe's answer was on its way", async () => {
    const h = await hostHarness();
    h.container.exitsOnSignal = false;
    h.engine.neverReady = true;
    expect((await h.request("POST", "/api/v1/wake")).status).toBe(202);
    await h.advanceTo(T0 + 90 * SECOND - 1);
    // A second early wake (another tab, say) probes; the engine answers ready, and the answer lands only after the
    // alarm, whose own probe found it not ready, has stopped the wake for its 90 s.
    h.engine.neverReady = false;
    const probe = holdPort(h, 8081, isReadiness, "answer-first");
    const pending = h.request("POST", "/api/v1/wake");
    await probe.reached;
    h.engine.neverReady = true;
    setNow(T0 + 90 * SECOND);
    h.storage.alarmAt = null;
    await h.host.alarm();
    expect(h.container.signals).toEqual([15]);
    probe.release();
    const answer = await pending;
    expect({ status: answer.status, body: await bodyOf(answer) })
      .toEqual({ status: 200, body: { engine: "restarting", prewake: false } });
  });
});
