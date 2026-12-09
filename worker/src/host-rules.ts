// The Durable Object's decisions, as pure functions of what it has stored and what the engine reported
// (ARCHITECTURE.md Section 9, "Waking and stopping"; D22 to D24). No clock and no storage here: the
// callers pass `now` and the rows, so each rule can be tested on its own.

import { overlapToday } from "./days";
import { HOST } from "./settings";

/** An awake interval: from the start call to the container's exit (open while it runs). */
export interface Interval {
  readonly startedMs: number;
  readonly endedMs: number | null;
}

/**
 * Awake time today (UTC), worked out from the stored intervals alone, the open one counting up to `now`
 * (D24): so the budget holds even when no alarm runs, and an interval that crosses 00:00 UTC counts for
 * each day only its own part.
 */
export function awakeTodayMs(intervals: readonly Interval[], now: number): number {
  let total = 0;
  for (const interval of intervals) total += overlapToday(interval.startedMs, interval.endedMs ?? now, now);
  return total;
}

export type BudgetState = "open" | "closed" | "stop";

/** D24: open; closed to new wakes and shows from 40 minutes; stop the container at 45 minutes (HOST, since 2026-12-09). */
export function budgetState(awakeMs: number): BudgetState {
  if (awakeMs >= HOST.budgetStopsAtMs) return "stop";
  if (awakeMs >= HOST.budgetClosesAtMs) return "closed";
  return "open";
}

/** What the engine report says (Section 9), as far as stopping goes. */
export interface ReportFacts {
  readonly runningShows: number;
  readonly idleForMs: number;
  readonly showRanSinceStart: boolean;
}

export type StopReason =
  | "budget" | "wake_timeout" | "reports_failed" | "no_show_requests" | "idle" | "idle_no_show" | "drained";

export interface StopInput {
  readonly now: number;
  /** When the wake began (the start call). */
  readonly wakeStartedMs: number;
  /** When the engine first answered ready, or null while waking. */
  readonly readyMs: number | null;
  readonly awakeTodayMs: number;
  /** The last request for a show (`POST /shows` or a show route), or null if none since the wake. */
  readonly lastShowRequestMs: number | null;
  /** Engine reports that failed in a row. */
  readonly failedReports: number;
  /** This check's engine report, or null if it failed. */
  readonly report: ReportFacts | null;
  /** When a drain began (Section 9), or null. */
  readonly drainSinceMs: number | null;
  /**
   * Whether a `POST /shows` was on its way to the engine while the report was read, or still is: the engine may
   * have made a show that the report, answered before it, does not list (M6's review). Its idleness then says
   * nothing, and the next alarm reads a report again.
   */
  readonly showMayBeStarting: boolean;
}

/**
 * Whether to stop the container now, and why (D23, D24, Section 9). In order: the budget's 45 minutes, a wake
 * not ready after 90 s; then, once ready, the stops that need no report (10 minutes with no request for a
 * show whatever the report says, a drain 30 minutes old), three failed reports in a row; then, from a report
 * that no show request overlapped, a drain once no show has run for its grace (3 minutes), and no show running
 * with the engine idle 5 minutes (2 if no show has run since the wake).
 *
 * The stops that need no report come before the failed reports (M6's fourth review): after a failed report the
 * alarm runs again sooner than a minute only for one of them (nextAlarmAt), and one at such an alarm is recorded under
 * the rule that made it. Such an alarm reads no report (EngineHost.tick, since M6's fifth review: the stop it was
 * planned for may have been put off meanwhile, and its read counted a second after the failed one), so a stop for
 * failed reports rests on reads a minute apart.
 */
export function decideStop(input: StopInput): StopReason | null {
  if (input.awakeTodayMs >= HOST.budgetStopsAtMs) return "budget";
  if (input.readyMs === null) {
    return input.now - input.wakeStartedMs >= HOST.wakeTimeoutMs ? "wake_timeout" : null;
  }
  const lastShowRequest = Math.max(input.lastShowRequestMs ?? input.wakeStartedMs, input.wakeStartedMs);
  if (input.now - lastShowRequest >= HOST.noShowRequestStopMs) return "no_show_requests";
  if (input.drainSinceMs !== null && input.now - input.drainSinceMs >= HOST.drainMaxMs) return "drained";
  if (input.failedReports >= HOST.failedReportsStop) return "reports_failed";
  const report = input.showMayBeStarting ? null : input.report;
  if (report !== null && report.runningShows === 0) {
    if (input.drainSinceMs !== null && report.idleForMs >= HOST.drainGraceMs) return "drained";
    if (report.showRanSinceStart && report.idleForMs >= HOST.idleStopMs) return "idle";
    if (!report.showRanSinceStart && report.idleForMs >= HOST.idleStopNoShowMs) return "idle_no_show";
  }
  return null;
}

/** Plain words for the log line of a stop (no visitor data). */
export const STOP_WORDS: Readonly<Record<StopReason, string>> = {
  budget: `the day's ${HOST.budgetStopsAtMs / 60_000} minutes are used`,
  wake_timeout: `not ready ${HOST.wakeTimeoutMs / 1000} s after the start`,
  reports_failed: `${HOST.failedReportsStop} engine reports failed in a row`,
  no_show_requests: `no request for a show for ${HOST.noShowRequestStopMs / 60_000} minutes`,
  idle: `no show for ${HOST.idleStopMs / 60_000} minutes`,
  idle_no_show: `the wake started no show in ${HOST.idleStopNoShowMs / 60_000} minutes`,
  drained: "drained",
};

export interface DueInput {
  readonly now: number;
  readonly wakeStartedMs: number;
  readonly readyMs: number | null;
  readonly awakeTodayMs: number;
  readonly lastShowRequestMs: number | null;
  /** The last engine report the Durable Object read, with when it read it. */
  readonly lastReport: (ReportFacts & { readonly atMs: number }) | null;
  /** The alarm's engine reports that failed in a row since the last good one (Section 9). */
  readonly failedReports: number;
  /** When the last of those failed, or null (then a minute from now). */
  readonly failedReportAtMs: number | null;
  readonly drainSinceMs: number | null;
  /** When a stop signal was sent, or null. */
  readonly stoppingSinceMs: number | null;
}

/**
 * When the alarm should run next (Section 9): every 2 s while waking, every 60 s while awake, and at the
 * exact time a stop falls due, whichever is first; never sooner than 1 s from now.
 *
 * After a failed report the next read is a minute after it (M6's fourth review): the times projected from the last
 * good report (its idle stop, a drain's grace) wait for a good one, and so does the 45-minute drain's start, which
 * every request begins as well; only a stop that needs no report (the budget's 45 minutes, 10 minutes with no show
 * request, a drain's 30 minutes) comes sooner, and that alarm decides those stops without reading a report
 * (EngineHost.tick, since M6's fifth review; the stop may have been put off by then). A failed report leaves the copy as it was, so once its projection
 * had passed, every alarm after a failed read ran 1 s after the one before: three failed reads took about 2 s (or 17 s
 * of 5 s timeouts), not the two minutes from the first to the third that Section 9 gives, and stopped the engine under
 * a show made since the copy's report (201, then 404).
 */
export function nextAlarmAt(input: DueInput): number {
  const { now } = input;
  const due: number[] = [];
  if (input.stoppingSinceMs !== null) {
    due.push(input.stoppingSinceMs + HOST.stopGraceMs, now + HOST.alarmWakingMs);
  } else if (input.readyMs === null) {
    due.push(now + HOST.alarmWakingMs, input.wakeStartedMs + HOST.wakeTimeoutMs);
  } else {
    const failedAt = input.failedReports > 0 ? input.failedReportAtMs : null;
    due.push((failedAt ?? now) + HOST.alarmAwakeMs);
    due.push(now + (HOST.budgetStopsAtMs - input.awakeTodayMs));
    const lastShowRequest = Math.max(input.lastShowRequestMs ?? input.wakeStartedMs, input.wakeStartedMs);
    due.push(lastShowRequest + HOST.noShowRequestStopMs);
    if (input.drainSinceMs !== null) due.push(input.drainSinceMs + HOST.drainMaxMs);
    if (input.failedReports === 0) {
      if (input.drainSinceMs === null) due.push(input.wakeStartedMs + HOST.uptimeDrainMs);
      const report = input.lastReport;
      if (report !== null && report.runningShows === 0) {
        const limit = report.showRanSinceStart ? HOST.idleStopMs : HOST.idleStopNoShowMs;
        due.push(report.atMs + (limit - report.idleForMs));
        if (input.drainSinceMs !== null) due.push(report.atMs + (HOST.drainGraceMs - report.idleForMs));
      }
    }
  }
  return Math.max(now + 1_000, Math.min(...due));
}

/** Section 9: the typical wake is the median of the latest wakes' durations (start call to ready). */
export function median(values: readonly number[]): number | null {
  if (values.length === 0) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const middle = Math.floor(sorted.length / 2);
  if (sorted.length % 2 === 1) return sorted[middle] ?? null;
  return Math.round(((sorted[middle - 1] ?? 0) + (sorted[middle] ?? 0)) / 2);
}

/** A running show as the engine report lists it. */
export interface RunningShowFacts {
  readonly showId: string;
  readonly visitor: string | null;
  readonly runningForMs: number;
}

/** A show that ended in the last 10 minutes, as the engine report lists it (added after M6's review). */
export interface EndedShowFacts {
  readonly showId: string;
  readonly visitor: string | null;
  /** From the show's creation to its end. */
  readonly ranForMs: number;
  /** How long ago it ended: a duration, so the two clocks never need to agree. */
  readonly endedForMs: number;
}

/** The engine report (Section 9), checked field by field: anything else is a failed report. */
export interface EngineReport extends ReportFacts {
  readonly apiVersion: number;
  readonly shows: readonly RunningShowFacts[];
  /** Null from an engine that does not list ended shows (one from before M6's review, during a deploy). */
  readonly endedShows: readonly EndedShowFacts[] | null;
  readonly stats: Readonly<Record<string, unknown>>;
}

export function parseReport(value: unknown): EngineReport {
  const fail = (what: string): never => {
    throw new Error(`the engine report has no valid ${what}`);
  };
  if (typeof value !== "object" || value === null) return fail("body");
  const body = value as Record<string, unknown>;
  const count = (field: string): number => {
    const v = body[field];
    return typeof v === "number" && Number.isFinite(v) && v >= 0 ? v : fail(field);
  };
  const duration = (show: Record<string, unknown>, field: string): number => {
    const v = show[field];
    return typeof v === "number" && Number.isFinite(v) && v >= 0 ? v : fail(field);
  };
  const entries = (field: string): Record<string, unknown>[] => {
    const list = body[field];
    if (!Array.isArray(list)) return fail(field);
    return list.map((entry: unknown) => {
      if (typeof entry !== "object" || entry === null) return fail(`${field} entry`);
      const show = entry as Record<string, unknown>;
      if (typeof show.showId !== "string") fail("showId");
      if (show.visitor !== null && typeof show.visitor !== "string") fail("visitor");
      return show;
    });
  };
  if (typeof body.showRanSinceStart !== "boolean") fail("showRanSinceStart");
  const shows = entries("shows").map((show) => ({ showId: show.showId as string, visitor: show.visitor as string | null,
    runningForMs: duration(show, "runningForMs") }));
  const endedShows = body.endedShows === undefined ? null : entries("endedShows").map((show) => ({
    showId: show.showId as string, visitor: show.visitor as string | null,
    ranForMs: duration(show, "ranForMs"), endedForMs: duration(show, "endedForMs") }));
  if (typeof body.stats !== "object" || body.stats === null) fail("stats");
  return {
    apiVersion: count("apiVersion"),
    runningShows: count("runningShows"),
    idleForMs: count("idleForMs"),
    showRanSinceStart: body.showRanSinceStart as boolean,
    shows,
    endedShows,
    stats: body.stats as Record<string, unknown>,
  };
}
