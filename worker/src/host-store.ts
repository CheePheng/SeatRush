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
   * Counts a show the engine created for a visitor, from its `201`'s arrival: a new show, or the replay of one whose
   * answer was lost (since M6's third review; a show counted already is not counted again). `wakeEndedMs` is the end of
   * its container's awake interval when the `201` is read after the container exited (M6's review): the show ended by
   * then, so it is counted with no show time rather than as running for good. Its `seen_ms` is its start, so it adds no
   * known time (`applyReportedShows`) until a report asked later lists it.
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
   * `seen_ms`: up to when the show's time is known, which no later report can take back (M6's fifth review; as fixed
   * after its sixth). The engine answered the report at some moment between `askedAt` and `now`, and gave its times as
   * durations back from that moment; so `now` less a duration is late by the time the answer took to arrive, and a later
   * report whose answer came back sooner gives an earlier time. `seen_ms` therefore comes from the asking, never from
   * an answer's arrival: a show listed running ran until `askedAt` at least (the engine answered later, with the show
   * running), and a show listed as ended ran until `askedAt - endedForMs` at least (it ended no sooner, since the answer
   * came after the asking). The end written from an ended listing, `now - endedForMs`, is later than the engine's end by
   * the answer's time, and a later report whose answer came back sooner moves it earlier, but never below `seen_ms`: no
   * end written here is earlier. A report answered before an end but read after it writes no end below `seen_ms`
   * either, though it lists the show running and so re-opens it until the next report (`ARCHITECTURE.md` Section 9).
   * In development the next wake's report writes none below `seen_ms` too, and re-opens a show the engine still
   * runs after a stop the object believes in, as the show ran on (M6's seventh review, item 2). An end counts in full
   * once no later report can move it: a show still open that a report no longer lists (above); an ended show that a
   * report asked after its end no longer lists, when the engine lists ended shows (it lists every show that ended in its
   * last 10 minutes, so it has forgotten this one, or the report is another container's); and every show at the
   * container's exit (`endRunningShows`). Since M6's fifth review until its sixth, an ended show counted in full as
   * known and a show first learned from the ended list was known to run until the answer's arrival, so a later report
   * took back known time, and a visitor told 00:00 UTC was let through at the next report.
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
      const ranUntil = askedAt - show.endedForMs;
      const known = this.rows("SELECT ended_ms FROM visitor_shows WHERE show_id = ?", show.showId)[0];
      if (known === undefined) {
        this.sql.exec("INSERT INTO visitor_shows (show_id, visitor, started_ms, ended_ms, seen_ms) VALUES (?, ?, ?, ?, ?)",
          show.showId, show.visitor, endedMs - show.ranForMs, endedMs, ranUntil);
        endedCount++;
        continue;
      }
      this.sql.exec("UPDATE visitor_shows SET seen_ms = MAX(seen_ms, ?) WHERE show_id = ?", ranUntil, show.showId);
      if (known.ended_ms === null || num(known.ended_ms) > endedMs) {
        if (known.ended_ms === null) endedCount++;
        this.sql.exec("UPDATE visitor_shows SET ended_ms = MAX(started_ms, seen_ms, ?) WHERE show_id = ?", endedMs,
          show.showId);
      }
    }
    for (const [showId, startedMs] of open) {
      if (listed.has(showId) || startedMs >= askedAt) continue;
      this.sql.exec("UPDATE visitor_shows SET ended_ms = ?, seen_ms = ? WHERE show_id = ?", now, now, showId);
      endedCount++;
    }
    if (ended !== null) {
      for (const row of this.rows("SELECT show_id FROM visitor_shows WHERE seen_ms < ended_ms AND ended_ms <= ?",
        askedAt)) {
        if (!listed.has(String(row.show_id))) {
          this.sql.exec("UPDATE visitor_shows SET seen_ms = ended_ms WHERE show_id = ?", row.show_id);
        }
      }
    }
    return endedCount;
  }

  /**
   * The container has stopped: every show still running ended then. From now on every show's end counts in full
   * (`seen_ms` is its end): no report of that container is read after its exit (`readReport`), and in development, where
   * the engine runs on through a stop the object believes in, the next wake's report moves no end below `seen_ms`.
   */
  endRunningShows(endedMs: number): void {
    this.sql.exec("UPDATE visitor_shows SET ended_ms = MAX(?, started_ms) WHERE ended_ms IS NULL", endedMs);
    this.sql.exec("UPDATE visitor_shows SET seen_ms = ended_ms WHERE seen_ms <> ended_ms");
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
   * The part of `visitorShowMsToday` that no later report can take back (M6's fifth review): each show counts only up to
   * `seen_ms`, up to when its time is known (`applyReportedShows`). A show still open may have ended since, and the next
   * report gives the end; a show ended by a report may have ended sooner than the end its answer gave, and a report that
   * comes back sooner moves it (an ended show counted in full here until M6's sixth review). Every end that no report
   * moves (the container's exit, a show no report lists any more) counts in full, as `seen_ms` is that end.
   */
  visitorKnownShowMsToday(visitor: string, now: number): number {
    let total = 0;
    for (const row of this.rows(
      "SELECT started_ms, ended_ms, seen_ms FROM visitor_shows WHERE visitor = ? AND (ended_ms IS NULL OR ended_ms > ?)",
      visitor, dayStartMs(now))) {
      const started = num(row.started_ms);
      const end = row.ended_ms === null ? now : num(row.ended_ms);
      total += overlapToday(started, Math.max(started, Math.min(num(row.seen_ms), end)), now);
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
