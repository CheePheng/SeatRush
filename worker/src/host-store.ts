// What the Durable Object keeps in its SQLite (ARCHITECTURE.md Section 3, D24, D25): each wake, which is
// also an awake interval (from the start call to the container's exit) and holds the wake time; each show
// counted for a visitor, with its running time; the day's salt; and a few values about the current wake.
// Nothing here is a raw IP address: a visitor is the day's salted hash. Times are Unix ms of the Durable
// Object's clock.

import { dayStartMs, overlapToday } from "./days";
import type { EndedShowFacts, Interval, RunningShowFacts } from "./host-rules";

export type WakeKind = "prewake" | "show" | "found";

export interface WakeRow {
  readonly id: number;
  readonly startedMs: number;
  readonly readyMs: number | null;
  readonly endedMs: number | null;
  readonly seenMs: number;
  readonly kind: WakeKind;
  readonly showRan: boolean;
  readonly stopReason: string | null;
}

const SCHEMA = [
  `CREATE TABLE IF NOT EXISTS wakes (
     id INTEGER PRIMARY KEY,
     started_ms INTEGER NOT NULL,
     ready_ms INTEGER,
     ended_ms INTEGER,
     seen_ms INTEGER NOT NULL,
     kind TEXT NOT NULL,
     show_ran INTEGER NOT NULL DEFAULT 0,
     stop_reason TEXT,
     outcome TEXT)`,
  `CREATE TABLE IF NOT EXISTS visitor_shows (
     show_id TEXT PRIMARY KEY,
     visitor TEXT NOT NULL,
     started_ms INTEGER NOT NULL,
     ended_ms INTEGER,
     seen_ms INTEGER NOT NULL)`,
  `CREATE INDEX IF NOT EXISTS visitor_shows_by_visitor ON visitor_shows (visitor, started_ms)`,
  `CREATE TABLE IF NOT EXISTS salts (day TEXT PRIMARY KEY, salt TEXT NOT NULL)`,
  `CREATE TABLE IF NOT EXISTS host_state (key TEXT PRIMARY KEY, value TEXT NOT NULL)`,
];

type Row = Record<string, SqlStorageValue>;

const KEEP_MS = 2 * 86_400_000;

export class HostStore {
  constructor(private readonly sql: SqlStorage) {}

  migrate(): void {
    for (const statement of SCHEMA) this.sql.exec(statement);
  }

  private rows(query: string, ...bindings: unknown[]): Row[] {
    return this.sql.exec<Row>(query, ...bindings).toArray();
  }

  // Wakes and awake intervals.

  /** The wake whose container has not been seen to exit, if any (at most one). */
  openWake(): WakeRow | null {
    const row = this.rows("SELECT * FROM wakes WHERE ended_ms IS NULL ORDER BY id DESC LIMIT 1")[0];
    return row ? wakeOf(row) : null;
  }

  wake(id: number): WakeRow | null {
    const row = this.rows("SELECT * FROM wakes WHERE id = ?", id)[0];
    return row ? wakeOf(row) : null;
  }

  insertWake(kind: WakeKind, now: number): WakeRow {
    const row = this.rows("INSERT INTO wakes (started_ms, seen_ms, kind) VALUES (?, ?, ?) RETURNING *", now, now, kind)[0];
    if (!row) throw new Error("the wake was not stored");
    return wakeOf(row);
  }

  markReady(id: number, now: number): void {
    this.sql.exec("UPDATE wakes SET ready_ms = ?, seen_ms = ? WHERE id = ? AND ready_ms IS NULL", now, now, id);
  }

  markSeen(id: number, now: number): void {
    this.sql.exec("UPDATE wakes SET seen_ms = ? WHERE id = ? AND ended_ms IS NULL AND seen_ms < ?", now, id, now);
  }

  markShowRan(id: number): void {
    this.sql.exec("UPDATE wakes SET show_ran = 1 WHERE id = ?", id);
  }

  setStopReason(id: number, reason: string): void {
    this.sql.exec("UPDATE wakes SET stop_reason = ? WHERE id = ? AND stop_reason IS NULL", reason, id);
  }

  closeWake(id: number, endedMs: number, outcome: string): void {
    this.sql.exec("UPDATE wakes SET ended_ms = ?, outcome = ? WHERE id = ? AND ended_ms IS NULL", endedMs, outcome, id);
  }

  /** The awake intervals that reach into the UTC day of `now`. */
  intervalsToday(now: number): Interval[] {
    return this.rows("SELECT started_ms, ended_ms FROM wakes WHERE ended_ms IS NULL OR ended_ms > ?", dayStartMs(now))
      .map((row) => ({ startedMs: num(row.started_ms), endedMs: row.ended_ms === null ? null : num(row.ended_ms) }));
  }

  /** D22: wakes begun today (UTC) that have ended without a show. */
  showLessWakesToday(now: number): number {
    const row = this.rows(
      "SELECT COUNT(*) AS n FROM wakes WHERE started_ms >= ? AND ended_ms IS NOT NULL AND show_ran = 0",
      dayStartMs(now))[0];
    return row ? num(row.n) : 0;
  }

  /** The durations (start call to ready) of the latest measured wakes, newest first, with their start. */
  latestWakes(count: number): { durationMs: number; startedMs: number }[] {
    return this.rows(
      "SELECT started_ms, ready_ms FROM wakes WHERE ready_ms IS NOT NULL ORDER BY id DESC LIMIT ?", count)
      .map((row) => ({ durationMs: num(row.ready_ms) - num(row.started_ms), startedMs: num(row.started_ms) }));
  }

  // Shows counted for visitors (D25).

  /**
   * Counts a show the engine created for a visitor (its `201`, not a replay). `wakeEndedMs` is the end of its
   * container's awake interval when the `201` is read after the container exited (M6's review): the show ended
   * by then, so it is counted with no show time rather than as running for good.
   */
  countShow(showId: string, visitor: string, now: number, wakeEndedMs: number | null = null): void {
    this.sql.exec(
      `INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)
       ON CONFLICT (show_id) DO NOTHING`,
      showId, visitor, now, wakeEndedMs === null ? null : Math.max(wakeEndedMs, now), now);
  }

  /**
   * The engine report's shows, read at `now` from a request sent at `askedAt`. Each running show is marked
   * running, and seen running at `askedAt` at least (a show the Durable Object did not count, say after an
   * eviction, is added from its running time). Each show the report lists as ended ends when the engine says it
   * did (added after M6's review; it ended at the report that no longer listed it, up to the alarm's minute
   * later), and is added from its own times if the object never counted it. A show still open that the report
   * does not list at all ends now (an engine that lists no ended shows, or one ended before the engine's 10
   * minutes of them), unless it was counted at or after `askedAt`: the report may have been answered before that
   * show existed (M6's review). Returns how many shows ended.
   *
   * `seen_ms` (since M6's fifth review): the latest moment the object knows the show was running, its `201`'s
   * arrival or the asking of a report that listed it running. The engine answered that report later, with the show
   * still running if it existed by then, so whatever end a later report gives it is no earlier.
   */
  applyReportedShows(running: readonly RunningShowFacts[], ended: readonly EndedShowFacts[] | null, now: number,
    askedAt: number): number {
    const open = new Map(this.rows("SELECT show_id, started_ms FROM visitor_shows WHERE ended_ms IS NULL")
      .map((row) => [String(row.show_id), num(row.started_ms)]));
    const listed = new Set<string>();
    for (const show of running) {
      if (show.visitor === null) continue;
      listed.add(show.showId);
      this.sql.exec(
        `INSERT INTO visitor_shows (show_id, visitor, started_ms, seen_ms) VALUES (?, ?, ?, ?)
         ON CONFLICT (show_id) DO UPDATE SET seen_ms = MAX(seen_ms, excluded.seen_ms), ended_ms = NULL`,
        show.showId, show.visitor, now - show.runningForMs, askedAt);
    }
    let endedCount = 0;
    for (const show of ended ?? []) {
      if (show.visitor === null) continue;
      listed.add(show.showId);
      const endedMs = now - show.endedForMs;
      const known = this.rows("SELECT ended_ms FROM visitor_shows WHERE show_id = ?", show.showId)[0];
      if (known === undefined) {
        this.sql.exec("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
          show.showId, show.visitor, endedMs - show.ranForMs, endedMs, now);
        endedCount++;
      } else if (known.ended_ms === null || num(known.ended_ms) > endedMs) {
        if (known.ended_ms === null) endedCount++;
        this.sql.exec("UPDATE visitor_shows SET ended_ms = MAX(started_ms, ?) WHERE show_id = ?", endedMs, show.showId);
      }
    }
    for (const [showId, startedMs] of open) {
      if (listed.has(showId) || startedMs >= askedAt) continue;
      this.sql.exec("UPDATE visitor_shows SET ended_ms = ? WHERE show_id = ?", now, showId);
      endedCount++;
    }
    return endedCount;
  }

  /** The container has stopped: every show still running ended then. */
  endRunningShows(endedMs: number): void {
    this.sql.exec("UPDATE visitor_shows SET ended_ms = MAX(?, started_ms) WHERE ended_ms IS NULL", endedMs);
  }

  /** The start times of a visitor's shows since `sinceMs`, oldest first. */
  visitorShowStarts(visitor: string, sinceMs: number): number[] {
    return this.rows("SELECT started_ms FROM visitor_shows WHERE visitor = ? AND started_ms > ? ORDER BY started_ms",
      visitor, sinceMs).map((row) => num(row.started_ms));
  }

  /** A visitor's show time today (UTC), a running show counting up to `now`. */
  visitorShowMsToday(visitor: string, now: number): number {
    let total = 0;
    for (const row of this.rows(
      "SELECT started_ms, ended_ms FROM visitor_shows WHERE visitor = ? AND (ended_ms IS NULL OR ended_ms > ?)",
      visitor, dayStartMs(now))) {
      total += overlapToday(num(row.started_ms), row.ended_ms === null ? now : num(row.ended_ms), now);
    }
    return total;
  }

  /**
   * The part of `visitorShowMsToday` that no later report can take back (M6's fifth review): a show still open counts
   * only up to the latest moment it is known to have run (`seen_ms`), since the engine may have ended it since, and its
   * next report then gives the end. An ended show counts in full, as there.
   */
  visitorKnownShowMsToday(visitor: string, now: number): number {
    let total = 0;
    for (const row of this.rows(
      "SELECT started_ms, ended_ms, seen_ms FROM visitor_shows WHERE visitor = ? AND (ended_ms IS NULL OR ended_ms > ?)",
      visitor, dayStartMs(now))) {
      const started = num(row.started_ms);
      const until = row.ended_ms === null ? Math.max(started, Math.min(num(row.seen_ms), now)) : num(row.ended_ms);
      total += overlapToday(started, until, now);
    }
    return total;
  }

  // The day's salt (D25): one per UTC day, random, and no old one is kept.

  salt(day: string, make: () => string): string {
    const row = this.rows("SELECT salt FROM salts WHERE day = ?", day)[0];
    if (row) return String(row.salt);
    const salt = make();
    this.sql.exec("INSERT INTO salts (day, salt) VALUES (?, ?)", day, salt);
    this.sql.exec("DELETE FROM salts WHERE day <> ?", day);
    return salt;
  }

  // Values about the current wake.

  get(key: string): string | null {
    const row = this.rows("SELECT value FROM host_state WHERE key = ?", key)[0];
    return row ? String(row.value) : null;
  }

  set(key: string, value: string | null): void {
    if (value === null) this.sql.exec("DELETE FROM host_state WHERE key = ?", key);
    else this.sql.exec("INSERT INTO host_state (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = excluded.value", key, value);
  }

  getJson<T>(key: string): T | null {
    const value = this.get(key);
    return value === null ? null : (JSON.parse(value) as T);
  }

  setJson(key: string, value: unknown): void {
    this.set(key, value === null ? null : JSON.stringify(value));
  }

  /** Drops what no rule looks at any more: shows and wakes over two days old (the last wakes are kept). */
  prune(now: number): void {
    this.sql.exec("DELETE FROM visitor_shows WHERE started_ms < ? AND ended_ms IS NOT NULL", now - KEEP_MS);
    this.sql.exec(
      `DELETE FROM wakes WHERE ended_ms IS NOT NULL AND ended_ms < ?
         AND id NOT IN (SELECT id FROM wakes WHERE ready_ms IS NOT NULL ORDER BY id DESC LIMIT 20)`,
      now - KEEP_MS);
  }
}

function num(value: SqlStorageValue | undefined): number {
  if (typeof value !== "number") throw new Error(`expected a number, got ${String(value)}`);
  return value;
}

function wakeOf(row: Row): WakeRow {
  return {
    id: num(row.id),
    startedMs: num(row.started_ms),
    readyMs: row.ready_ms === null ? null : num(row.ready_ms),
    endedMs: row.ended_ms === null ? null : num(row.ended_ms),
    seenMs: num(row.seen_ms),
    kind: String(row.kind) as WakeKind,
    showRan: num(row.show_ran) === 1,
    stopReason: row.stop_reason === null ? null : String(row.stop_reason),
  };
}
