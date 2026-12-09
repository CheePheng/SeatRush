// The Durable Object's rules as pure functions (Section 9; D22 to D24): the budget from stored intervals,
// the rollover at 00:00 UTC, each stop decision from engine reports, and when the alarm runs next.

import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
  awakeTodayMs, budgetState, decideStop, median, nextAlarmAt, parseReport, type ReportFacts, type StopInput,
} from "../src/host-rules";
import { HOST } from "../src/settings";
import { HOUR, MINUTE, SECOND, T0 } from "./support/fakes";

const MIDNIGHT = Date.UTC(2026, 11, 5, 0, 0, 0);

describe("the daily budget, from the stored intervals alone", () => {
  it("adds the closed intervals of today and the open one up to now", () => {
    const now = T0;
    const intervals = [
      { startedMs: now - 5 * HOUR, endedMs: now - 4 * HOUR },
      { startedMs: now - 3 * HOUR, endedMs: now - 2 * HOUR - 30 * MINUTE },
      { startedMs: now - 10 * MINUTE, endedMs: null },
    ];
    expect(awakeTodayMs(intervals, now)).toBe(HOUR + 30 * MINUTE + 10 * MINUTE);
    expect(awakeTodayMs(intervals, now + 5 * MINUTE)).toBe(HOUR + 30 * MINUTE + 15 * MINUTE);
  });

  it("is open below 40 minutes, closed from 40 minutes, and stops at 45 minutes", () => {
    // 2 h 50 min and 3 h until 2026-12-09: lowered so that nothing is spent past the $5 plan (Section 10).
    expect(budgetState(40 * MINUTE - 1)).toBe("open");
    expect(budgetState(40 * MINUTE)).toBe("closed");
    expect(budgetState(45 * MINUTE - 1)).toBe("closed");
    expect(budgetState(45 * MINUTE)).toBe("stop");
  });

  it("closes and stops as an open interval runs on, with no alarm to update anything", () => {
    const start = T0 - 30 * MINUTE;
    const earlier = [{ startedMs: T0 - 5 * HOUR, endedMs: T0 - 5 * HOUR + 15 * MINUTE }];
    const intervals = [...earlier, { startedMs: start, endedMs: null }];
    expect(budgetState(awakeTodayMs(intervals, start + 25 * MINUTE - 1))).toBe("open");
    expect(budgetState(awakeTodayMs(intervals, start + 25 * MINUTE))).toBe("closed");
    expect(budgetState(awakeTodayMs(intervals, start + 30 * MINUTE - 1))).toBe("closed");
    expect(budgetState(awakeTodayMs(intervals, start + 30 * MINUTE))).toBe("stop");
  });

  it("rolls over at 00:00 UTC: yesterday's time stops counting, and an interval across midnight counts its own part", () => {
    const yesterday = [
      { startedMs: MIDNIGHT - 5 * HOUR, endedMs: MIDNIGHT - 2 * HOUR },
      { startedMs: MIDNIGHT - 30 * MINUTE, endedMs: null },
    ];
    expect(awakeTodayMs(yesterday, MIDNIGHT - 1)).toBe(3 * HOUR + 30 * MINUTE - 1);
    expect(budgetState(awakeTodayMs(yesterday, MIDNIGHT - 1))).toBe("stop");
    expect(awakeTodayMs(yesterday, MIDNIGHT)).toBe(0);
    expect(budgetState(awakeTodayMs(yesterday, MIDNIGHT))).toBe("open");
    expect(awakeTodayMs(yesterday, MIDNIGHT + 20 * MINUTE)).toBe(20 * MINUTE);
    const closedAcross = [{ startedMs: MIDNIGHT - HOUR, endedMs: MIDNIGHT + 15 * MINUTE }];
    expect(awakeTodayMs(closedAcross, MIDNIGHT + HOUR)).toBe(15 * MINUTE);
  });
});

function input(overrides: Partial<StopInput>): StopInput {
  return {
    now: T0,
    wakeStartedMs: T0 - 20 * MINUTE,
    readyMs: T0 - 20 * MINUTE + 4 * SECOND,
    awakeTodayMs: 20 * MINUTE,
    lastShowRequestMs: T0 - SECOND,
    failedReports: 0,
    report: { runningShows: 1, idleForMs: 0, showRanSinceStart: true },
    drainSinceMs: null,
    showMayBeStarting: false,
    ...overrides,
  };
}

const idle = (idleForMs: number, showRanSinceStart = true): ReportFacts =>
  ({ runningShows: 0, idleForMs, showRanSinceStart });

describe("each stop decision, from engine reports", () => {
  it("keeps a running show's engine awake", () => {
    expect(decideStop(input({}))).toBeNull();
  });

  it("stops 5 minutes after the last show ended", () => {
    expect(decideStop(input({ report: idle(5 * MINUTE - 1) }))).toBeNull();
    expect(decideStop(input({ report: idle(5 * MINUTE) }))).toBe("idle");
  });

  it("stops 2 minutes after a wake that started no show", () => {
    expect(decideStop(input({ report: idle(2 * MINUTE - 1, false) }))).toBeNull();
    expect(decideStop(input({ report: idle(2 * MINUTE, false) }))).toBe("idle_no_show");
  });

  it("stops after 10 minutes with no request for a show, whatever the report says", () => {
    const running = { runningShows: 2, idleForMs: 0, showRanSinceStart: true };
    expect(decideStop(input({ report: running, lastShowRequestMs: T0 - 10 * MINUTE + 1 }))).toBeNull();
    expect(decideStop(input({ report: running, lastShowRequestMs: T0 - 10 * MINUTE }))).toBe("no_show_requests");
    // With no show request since the wake, the 10 minutes count from the wake.
    expect(decideStop(input({ report: running, lastShowRequestMs: null, wakeStartedMs: T0 - 10 * MINUTE })))
      .toBe("no_show_requests");
    // A show request from before this wake does not count.
    expect(decideStop(input({ report: running, lastShowRequestMs: T0 - HOUR, wakeStartedMs: T0 - 9 * MINUTE })))
      .toBeNull();
  });

  it("stops after 3 failed reports in a row", () => {
    expect(decideStop(input({ report: null, failedReports: 2 }))).toBeNull();
    expect(decideStop(input({ report: null, failedReports: 3 }))).toBe("reports_failed");
  });

  it("records a stop that needs no report under its own rule, though 3 reports failed", () => {
    // Added after M6's fourth review: after a failed report the alarm runs sooner than a minute only for these stops
    // (nextAlarmAt), so a stop for failed reports always rests on reads a minute apart. They came after it.
    expect(decideStop(input({ report: null, failedReports: 3, lastShowRequestMs: T0 - 10 * MINUTE })))
      .toBe("no_show_requests");
    expect(decideStop(input({ report: null, failedReports: 3, drainSinceMs: T0 - 30 * MINUTE }))).toBe("drained");
    expect(decideStop(input({ report: null, failedReports: 3, awakeTodayMs: 45 * MINUTE }))).toBe("budget");
  });

  it("stops at 45 minutes of awake time today, whatever is running", () => {
    expect(decideStop(input({ awakeTodayMs: 45 * MINUTE - 1 }))).toBeNull();
    expect(decideStop(input({ awakeTodayMs: 45 * MINUTE }))).toBe("budget");
  });

  it("stops a wake that is not ready 90 s after the start", () => {
    const waking = { readyMs: null, wakeStartedMs: T0 - 90 * SECOND + 1, report: null };
    expect(decideStop(input(waking))).toBeNull();
    expect(decideStop(input({ ...waking, wakeStartedMs: T0 - 90 * SECOND }))).toBe("wake_timeout");
  });

  it("stops a drain once no show has run for 3 minutes, or 30 minutes after it began", () => {
    // Not at once (changed after M6's review), and not after a minute (its second review): the page of the show that
    // just ended polls once a second, but a page hidden then polls only when it is shown, up to 3 minutes later.
    expect(decideStop(input({ drainSinceMs: T0 - MINUTE, report: idle(10 * SECOND) }))).toBeNull();
    expect(decideStop(input({ drainSinceMs: T0 - MINUTE, report: idle(MINUTE) }))).toBeNull();
    expect(decideStop(input({ drainSinceMs: T0 - MINUTE, report: idle(3 * MINUTE - 1) }))).toBeNull();
    expect(decideStop(input({ drainSinceMs: T0 - MINUTE, report: idle(3 * MINUTE) }))).toBe("drained");
    expect(decideStop(input({ drainSinceMs: T0 - MINUTE, report: idle(10 * MINUTE, false) }))).toBe("drained");
    expect(decideStop(input({ drainSinceMs: T0 - 30 * MINUTE + 1 }))).toBeNull();
    expect(decideStop(input({ drainSinceMs: T0 - 30 * MINUTE }))).toBe("drained");
  });

  it("gives a drained show's page as long to come back as the engine gives it (D19's pause, D21's quiet minute)", () => {
    // M6's second review: the grace was a minute, though the engine keeps the show of a page that said it was hidden
    // for up to the 3 minutes of pause; such a page, back after a minute, lost its result during a drain.
    const settings = JSON.parse(readFileSync(new URL("../../shared/show-settings.json", import.meta.url), "utf8")) as {
      timers: { awayLimitMs: number }; limits: { quietAfterWallMs: number };
    };
    expect(settings.timers.awayLimitMs).toBe(3 * MINUTE);
    expect(HOST.drainGraceMs).toBeGreaterThanOrEqual(Math.max(settings.timers.awayLimitMs, settings.limits.quietAfterWallMs));
    expect(HOST.drainGraceMs).toBeLessThan(HOST.idleStopMs);
  });

  it("takes nothing about idleness from a report that a show request overlapped", () => {
    // Added after M6's review: a POST /shows in flight while the report was read may have made a show it does not
    // list, so neither the idle stops nor a drain's stop may act on it.
    const starting = { showMayBeStarting: true };
    expect(decideStop(input({ ...starting, report: idle(5 * MINUTE) }))).toBeNull();
    expect(decideStop(input({ ...starting, report: idle(2 * MINUTE, false) }))).toBeNull();
    expect(decideStop(input({ ...starting, drainSinceMs: T0 - MINUTE, report: idle(10 * MINUTE) }))).toBeNull();
    // The rules that do not rest on the report's idleness still stop the engine.
    expect(decideStop(input({ ...starting, awakeTodayMs: 45 * MINUTE }))).toBe("budget");
    expect(decideStop(input({ ...starting, report: null, failedReports: 3 }))).toBe("reports_failed");
    expect(decideStop(input({ ...starting, lastShowRequestMs: T0 - 10 * MINUTE }))).toBe("no_show_requests");
    expect(decideStop(input({ ...starting, drainSinceMs: T0 - 30 * MINUTE }))).toBe("drained");
  });
});

describe("when the alarm runs next", () => {
  const due = {
    now: T0,
    wakeStartedMs: T0 - 20 * MINUTE,
    readyMs: T0 - 20 * MINUTE + 4 * SECOND,
    awakeTodayMs: 20 * MINUTE,
    lastShowRequestMs: T0 - SECOND,
    lastReport: { runningShows: 1, idleForMs: 0, showRanSinceStart: true, atMs: T0 },
    failedReports: 0,
    failedReportAtMs: null,
    drainSinceMs: null,
    stoppingSinceMs: null,
  };

  it("runs every 2 s while waking, and every 60 s while awake", () => {
    expect(nextAlarmAt({ ...due, readyMs: null, wakeStartedMs: T0 - SECOND })).toBe(T0 + 2 * SECOND);
    expect(nextAlarmAt(due)).toBe(T0 + MINUTE);
  });

  it("runs at the exact time a stop falls due", () => {
    expect(nextAlarmAt({ ...due, lastReport: { ...idle(4 * MINUTE + 30 * SECOND), atMs: T0 } })).toBe(T0 + 30 * SECOND);
    expect(nextAlarmAt({ ...due, lastReport: { ...idle(100 * SECOND, false), atMs: T0 } })).toBe(T0 + 20 * SECOND);
    expect(nextAlarmAt({ ...due, lastShowRequestMs: T0 - 9 * MINUTE - 50 * SECOND })).toBe(T0 + 10 * SECOND);
    expect(nextAlarmAt({ ...due, awakeTodayMs: 45 * MINUTE - 15 * SECOND })).toBe(T0 + 15 * SECOND);
    expect(nextAlarmAt({ ...due, wakeStartedMs: T0 - 44 * MINUTE - 30 * SECOND })).toBe(T0 + 30 * SECOND);
    expect(nextAlarmAt({ ...due, drainSinceMs: T0 - 29 * MINUTE - 45 * SECOND })).toBe(T0 + 15 * SECOND);
    expect(nextAlarmAt({ ...due, stoppingSinceMs: T0 - 9 * SECOND })).toBe(T0 + SECOND);
    // During a drain, 3 minutes after the last show ended (added after M6's review; a minute until its second).
    expect(nextAlarmAt({ ...due, drainSinceMs: T0 - 10 * MINUTE,
      lastReport: { ...idle(2 * MINUTE + 20 * SECOND), atMs: T0 } })).toBe(T0 + 40 * SECOND);
  });

  it("never runs sooner than 1 s from now", () => {
    expect(nextAlarmAt({ ...due, lastShowRequestMs: T0 - HOUR })).toBe(T0 + SECOND);
  });

  it("after a failed report, reads again a minute later; only a stop that needs no report comes sooner", () => {
    // Added after M6's fourth review. A failed report leaves the copy as it was: with its projected stop past, every
    // alarm after a failed read ran 1 s after the one before (T0 + SECOND in the first three), so the three failed
    // reads that stop the engine took about 2 s, not a minute apart.
    const failed = { ...due, failedReports: 1 };
    const pastIdle = { ...idle(5 * MINUTE + 10 * SECOND), atMs: T0 - 10 * SECOND };
    expect(nextAlarmAt({ ...failed, lastReport: pastIdle })).toBe(T0 + MINUTE);
    expect(nextAlarmAt({ ...failed, lastReport: { ...idle(2 * MINUTE + 3 * SECOND, false), atMs: T0 - 3 * SECOND } }))
      .toBe(T0 + MINUTE);
    expect(nextAlarmAt({ ...failed, drainSinceMs: T0 - 10 * MINUTE,
      lastReport: { ...idle(3 * MINUTE + SECOND), atMs: T0 - SECOND } })).toBe(T0 + MINUTE);
    // A projection still ahead waits for a good report too, and so does the 45-minute drain's start (every request
    // begins it as well).
    expect(nextAlarmAt({ ...failed, lastReport: { ...idle(4 * MINUTE + 30 * SECOND), atMs: T0 } })).toBe(T0 + MINUTE);
    expect(nextAlarmAt({ ...failed, wakeStartedMs: T0 - 44 * MINUTE - 30 * SECOND })).toBe(T0 + MINUTE);
    // The stops that need no report still come on time: that alarm stops the engine whatever its read gives.
    expect(nextAlarmAt({ ...failed, awakeTodayMs: 45 * MINUTE - 15 * SECOND })).toBe(T0 + 15 * SECOND);
    expect(nextAlarmAt({ ...failed, lastShowRequestMs: T0 - 9 * MINUTE - 50 * SECOND })).toBe(T0 + 10 * SECOND);
    expect(nextAlarmAt({ ...failed, drainSinceMs: T0 - 29 * MINUTE - 45 * SECOND })).toBe(T0 + 15 * SECOND);
    // With no failed report, a projection that has passed still brings the alarm back a second later (Section 9,
    // item 4: a report a Join overlapped).
    expect(nextAlarmAt({ ...due, lastReport: pastIdle })).toBe(T0 + SECOND);
  });

  it("after a failed report, plans the next read a minute after the failure, from an alarm that read none", () => {
    // Added after M6's fifth review: an alarm sooner than a minute after a failed report (one planned for a stop that
    // needs no report, put off meanwhile) reads none, and the next read is a minute after the failed one, not after it.
    const failedAt = { ...due, failedReports: 1, failedReportAtMs: T0 - 50 * SECOND };
    expect(nextAlarmAt(failedAt)).toBe(T0 + 10 * SECOND);
    expect(nextAlarmAt({ ...failedAt, failedReports: 2 })).toBe(T0 + 10 * SECOND);
    // A stop that needs no report still comes first if it is sooner.
    expect(nextAlarmAt({ ...failedAt, awakeTodayMs: 45 * MINUTE - 5 * SECOND })).toBe(T0 + 5 * SECOND);
    // Never sooner than 1 s from now; and with no failed report the time of an old failure means nothing.
    expect(nextAlarmAt({ ...failedAt, failedReportAtMs: T0 - 2 * MINUTE })).toBe(T0 + SECOND);
    expect(nextAlarmAt({ ...failedAt, failedReports: 0 })).toBe(T0 + MINUTE);
  });
});

describe("the typical wake and the engine report", () => {
  it("takes the median of the latest wakes", () => {
    expect(median([])).toBeNull();
    expect(median([4000])).toBe(4000);
    expect(median([5000, 3000, 4000])).toBe(4000);
    expect(median([3000, 4000, 5000, 6000])).toBe(4500);
  });

  it("refuses a report that is not the engine's", () => {
    const good = { apiVersion: 1, runningShows: 0, idleForMs: 5, showRanSinceStart: false, shows: [], stats: {} };
    expect(parseReport(good).runningShows).toBe(0);
    const ended = { showId: "s", visitor: "v", ranForMs: 50_000, endedForMs: 3_000 };
    for (const bad of [null, "text", { ...good, runningShows: -1 }, { ...good, showRanSinceStart: "no" },
      { ...good, shows: [{ showId: 1, visitor: null, runningForMs: 1 }] }, { ...good, stats: null },
      { ...good, idleForMs: Number.NaN }, { ...good, endedShows: "none" }, { ...good, endedShows: [null] },
      { ...good, endedShows: [{ ...ended, endedForMs: -1 }] }, { ...good, endedShows: [{ ...ended, ranForMs: "50" }] },
      { ...good, endedShows: [{ ...ended, visitor: 7 }] }]) {
      expect(() => parseReport(bad)).toThrow();
    }
  });

  it("reads the shows that ended, and takes a report without them for an engine from before M6's review", () => {
    const good = { apiVersion: 1, runningShows: 0, idleForMs: 5, showRanSinceStart: true, shows: [], stats: {} };
    const ended = [{ showId: "s", visitor: "v", ranForMs: 50_000, endedForMs: 3_000 },
      { showId: "c", visitor: null, ranForMs: 10, endedForMs: 0 }];
    expect(parseReport({ ...good, endedShows: ended }).endedShows).toEqual(ended);
    expect(parseReport(good).endedShows).toBeNull();
  });
});
