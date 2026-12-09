// EngineHost, the one Durable Object (ARCHITECTURE.md Sections 3, 4 and 9; D2, D3, D22 to D25). It wakes,
// watches and stops the engine's container, passes show requests to it, and answers `/status`, `/wake`
// and `/engine/stats` itself. It keeps in SQLite the awake intervals that make the daily budget, each
// wake's time, the show-less wakes, the day's salt, and each visitor's shows; so every guard below is
// worked out again on every request and every alarm, and holds even if the alarm stops.
//
// Logs: one line per wake, readiness, drain, stop and show end, and errors; never a request, an address,
// a token, a key or a visitor hash.
//
// Awaits (M6's two reviews): the input gate is open while the object waits for the container (a readiness probe,
// the engine report, inspect(), a forwarded request), so the alarm, other requests and monitor() run in between.
// Code that acts after such an await reads what it acts on again after it, never the rows it read before: whether
// the wake is still the open one with its container running, and whether it is ready by now; a stop or a drain;
// the budget and the visitor's limits.

import { DurableObject } from "cloudflare:workers";
import { nextDayStartMs, overlapToday, utcDay } from "./days";
import { enginePorts, type EnginePorts } from "./engine-ports";
import type { Env } from "./env";
import { allowlistedRequest, apiResponse, ENGINE_API_HEADER, IDEMPOTENCY_KEY_HEADER, VISITOR_HEADER } from "./forward";
import {
  awakeTodayMs, budgetState, decideStop, median, nextAlarmAt, parseReport, STOP_WORDS,
  type EngineReport, type ReportFacts, type StopReason,
} from "./host-rules";
import { HostStore, type WakeKind, type WakeRow } from "./host-store";
import {
  closedForToday, engineAsleep, engineRestarting, engineWaking, internalError, invalidRequest, json, notFound,
  showNotFound, visitorDailyLimit, visitorHourlyLimit,
} from "./problems";
import { matchRoute } from "./routes";
import { ENGINE_API_VERSION, HOST, TIME } from "./settings";

/** The engine's state as `/status` gives it (Section 5; Appendix A, "For engineers"). */
export type EngineState = "asleep" | "waking" | "ready" | "restarting";

interface Stopping {
  readonly wakeId: number;
  readonly sinceMs: number;
  readonly reason: StopReason;
}

interface Drain {
  readonly wakeId: number;
  readonly sinceMs: number;
  readonly reason: "uptime" | "new_image" | "api_version";
}

/** The stats copy (Section 9): the last engine report's numbers, without its shows' visitor hashes. */
interface StatsCopy extends ReportFacts {
  readonly wakeId: number;
  readonly atMs: number;
  readonly stats: Readonly<Record<string, unknown>>;
}

/**
 * A `POST /shows` that may have made a show the object has not counted (M6's second and third reviews): one on its way
 * to the engine, or one whose answer was lost (none came, or a `201` whose show id could not be read).
 */
interface Join {
  readonly visitor: string;
  readonly key: string;
  /** The wake it was forwarded to, and when. */
  readonly wakeId: number;
  readonly sinceMs: number;
  /** `creationEvents` once its answer was lost (the end of its forward), or null while it is on its way. */
  lostAtEvent: number | null;
}

/** A refresh of the stats copy that `GET /engine/stats` began (M6's third review). */
interface StatsRefresh {
  readonly wakeId: number;
  readonly startedMs: number;
  /** The read while it is on its way; null once it is done. */
  running: Promise<void> | null;
  /** Whether it failed, once it is done. */
  failed: boolean;
}

/** Who reads the engine report: the alarm's reads alone count towards its three failed reports in a row. */
type ReportReader = "alarm" | "stats";

/** A forwarded request's answer. `answered` is false when none came, and `response` is then the object's 500. */
interface Forwarded {
  readonly response: Response;
  readonly answered: boolean;
}

const KEY = {
  stopping: "stopping",
  drain: "drain",
  failedReports: "failed_reports",
  /** When the alarm's last failed report failed (M6's fifth review): its next read is a minute after that. */
  failedReportAt: "failed_report_at_ms",
  lastShowRequest: "last_show_request_ms",
  stats: "stats",
  /** Where this object runs (Section 14), once the trace has named it. */
  hostColo: "host_colo",
} as const;

/** How often a request writes that it saw the container running (the end of a gone container's interval). */
const SEEN_EVERY_MS = 5_000;

/** The HTTP transport's belief that the dev engine runs (engine-ports.ts, RunningFlag). Not wake state. */
const DEV_ENGINE_RUNNING = "dev_engine_running";

const DRAIN_WORDS: Readonly<Record<Drain["reason"], string>> = {
  uptime: `${HOST.uptimeDrainMs / 60_000} minutes of uptime`,
  new_image: "a deploy changed the image",
  api_version: "the engine speaks another API version",
};

export class EngineHost extends DurableObject<Env> {
  private readonly store: HostStore;

  private readonly ports: EnginePorts | null;

  private readonly portsError: string | null;

  /** The wake whose `monitor()` this instance watches. */
  private watching: number | null = null;

  /**
   * `POST /shows` requests on their way to the engine and not answered yet, and a count of each one's start and
   * end (M6's review). The alarm may run while one is (the input gate is open during a fetch to the container),
   * and the engine lists a show only once it has made it, so a report read meanwhile may miss it; the alarm
   * then takes nothing about idleness from that report. Kept in memory: no request outlives this instance.
   */
  private creating = 0;

  private creationEvents = 0;

  /**
   * The same requests by visitor and idempotency key, from when they are forwarded until their show is counted (M6's
   * second review): each may make a show of the visitor's hour at any moment, so the visitor's limits count them, or
   * two Joins of one visitor at once both passed the hourly one. A Join whose answer was lost stays here after its
   * request (M6's third review: the engine may have made its show, and the next Join of the visitor made an 11th)
   * until the object knows: a report asked after it, which lists the show if the engine made it; a `201` for its key;
   * or its container's exit. In memory too: a restarted object forgets them, and its next report counts the show, as
   * it counts any show the object missed.
   */
  private joins: Join[] = [];

  /** The last refresh of the stats copy that `/engine/stats` began, for one at a time and at most every 5 s. */
  private statsRefresh: StatsRefresh | null = null;

  /** When this instance last asked the trace where it runs (hostColo), for at most one ask a minute. */
  private coloAskedMs: number | null = null;

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.store = new HostStore(ctx.storage.sql);
    let ports: EnginePorts | null = null;
    let portsError: string | null = null;
    const store = this.store;
    try {
      ports = enginePorts(ctx.container, env, {
        // The belief outlives an eviction (workerd evicts an idle object within a minute; the alarm marks the
        // wake seen every minute) but not a stopped `wrangler dev`: a wake last seen longer ago than the
        // inactivity timeout is settled as production settles a container that went ("found stopped").
        get: () => {
          if (store.get(DEV_ENGINE_RUNNING) !== "1") return false;
          const wake = store.openWake();
          return wake !== null && Date.now() - wake.seenMs < HOST.inactivityTimeoutMs;
        },
        set: (running) => store.set(DEV_ENGINE_RUNNING, running ? "1" : null),
      });
    } catch (error) {
      portsError = describe(error);
    }
    this.ports = ports;
    this.portsError = portsError;
    void ctx.blockConcurrencyWhile(async () => {
      this.store.migrate();
      // A deploy or a restart of this object clears the inactivity timeout and drops the old monitor()
      // (Section 9): set both again if a container is running.
      if (this.ports?.running()) {
        const wake = this.store.openWake();
        if (wake) this.watch(wake.id);
        await this.ports.setInactivityTimeout(HOST.inactivityTimeoutMs)
          .catch((error: unknown) => console.error(`engine host: setInactivityTimeout failed: ${describe(error)}`));
      }
    });
  }

  // The day's salt, for the Worker's isolate cache (RPC; Section 11). Never logged.

  daySalt(): { day: string; salt: string } {
    const day = utcDay(Date.now());
    return { day, salt: this.store.salt(day, randomSalt) };
  }

  // Requests, forwarded by the Worker only (the routing table's paths, allowlisted headers).

  override async fetch(request: Request): Promise<Response> {
    const match = matchRoute(request.method, new URL(request.url).pathname);
    if (match.kind !== "route") return notFound();
    const ports = this.ports;
    if (ports === null) {
      const errorId = crypto.randomUUID();
      console.error(`engine host: no engine transport: error ${errorId}: ${this.portsError}`);
      return internalError(errorId);
    }
    try {
      const now = Date.now();
      await this.prepare(ports, now);
      switch (match.route.name) {
        case "status":
          return await this.status(ports);
        case "wake":
          return await this.wake(ports, now);
        case "stats":
          return await this.stats(ports, now);
        case "createShow":
          return await this.createShow(ports, request, now);
        default:
          return await this.showRequest(ports, request, now);
      }
    } catch (error) {
      const errorId = crypto.randomUUID();
      console.error(`engine host: a request failed: error ${errorId}: ${describe(error)}`);
      return internalError(errorId);
    }
  }

  /**
   * What every request does first (Section 9): notice a container that is gone, re-arm a missing alarm
   * while one runs, and repeat the budget and uptime checks, so the guards hold even if the alarm stopped.
   */
  private async prepare(ports: EnginePorts, now: number): Promise<void> {
    this.settleGone(ports, now);
    if (!ports.running()) return;
    let wake = this.store.openWake();
    if (wake === null) {
      // A container this object has no wake for (it should not happen): count it from now.
      wake = this.store.insertWake("found", now);
      this.watch(wake.id);
    }
    if (now - wake.seenMs >= SEEN_EVERY_MS) this.store.markSeen(wake.id, now);
    if (budgetState(this.awakeToday(now)) === "stop") await this.stop(ports, wake, "budget", now);
    else if (now - wake.startedMs >= HOST.uptimeDrainMs) this.beginDrain(ports, wake, "uptime", now);
    if ((await this.ctx.storage.getAlarm()) === null) {
      await this.ctx.storage.setAlarm(this.alarmTime(ports, Date.now()));
    }
  }

  // GET /api/v1/status: the Durable Object's own state, never a wake (Section 4, Page load).

  private async status(ports: EnginePorts): Promise<Response> {
    const hostColo = await this.hostColo(Date.now());
    const wake = this.store.openWake();
    // Probed while waking (Section 4, Wake), never while stopping. probe() would mark nothing then, but the probe
    // itself goes to an engine that is shutting down, often one stopped for not answering readiness in 90 s, and the
    // page's /status would wait for it, up to 5 s (M6's third review; tested).
    if (wake !== null && wake.readyMs === null && ports.running() && this.stopping() === null) {
      await this.probe(ports, wake);
    }
    const now = Date.now();
    const awake = this.awakeToday(now);
    const closed = budgetState(awake) !== "open";
    const current = this.store.openWake();
    const engine = this.engineState(ports, current);
    const latest = this.store.latestWakes(HOST.typicalWakeSample);
    return json(200, {
      engine,
      awakeForMs: (engine === "ready" || engine === "restarting") && current?.readyMs != null
        ? now - current.readyMs : null,
      boxOffice: closed ? "closed" : "open",
      reopensAt: closed ? new Date(nextDayStartMs(now)).toISOString() : null,
      typicalWakeMs: median(latest.map((entry) => entry.durationMs)),
      wakesMeasured: latest.length,
      latestWakeAt: latest[0] ? new Date(latest[0].startedMs).toISOString() : null,
      latestWakeMs: latest[0]?.durationMs ?? null,
      budget: { usedTodayMs: awake, closesAtMs: HOST.budgetClosesAtMs, stopsAtMs: HOST.budgetStopsAtMs },
      limits: {
        showsPerHourPerVisitor: HOST.visitorShowsPerHour,
        showMinutesPerDayPerVisitor: HOST.visitorShowMsPerDay / TIME.MINUTE,
        sleepsAfterLastShowMs: HOST.idleStopMs,
        awakeMinutesPerDay: HOST.budgetStopsAtMs / TIME.MINUTE,
      },
      hostColo,
    });
  }

  /**
   * Where this object runs (Section 14, M9): the `colo` line of the trace that Cloudflare answers the object's own
   * fetch of `COLO_TRACE_URL` with (set in production only), stored once known. Best effort, and asked by `/status`
   * at most once a minute until known; null until then, and always in development.
   */
  private async hostColo(now: number): Promise<string | null> {
    const known = this.store.get(KEY.hostColo);
    const url = this.env.COLO_TRACE_URL;
    if (known !== null || url === undefined || url === "") return known;
    if (this.coloAskedMs !== null && now - this.coloAskedMs < TIME.MINUTE) return null;
    this.coloAskedMs = now;
    try {
      const response = await fetch(url, { signal: AbortSignal.timeout(HOST.managementTimeoutMs) });
      const colo = /^colo=([A-Z]{3})$/m.exec(await response.text())?.[1] ?? null;
      if (colo === null) {
        console.warn(`engine host: the trace named no colo (${response.status})`);
        return null;
      }
      this.store.set(KEY.hostColo, colo);
      return colo;
    } catch (error) {
      console.warn(`engine host: the trace failed: ${describe(error)}`);
      return null;
    }
  }

  // POST /api/v1/wake: the early wake (D22).

  private async wake(ports: EnginePorts, now: number): Promise<Response> {
    if (budgetState(this.awakeToday(now)) !== "open") return this.closed(now);
    let wake: WakeRow | null;
    if (ports.running()) {
      if (this.stopping() !== null || this.drain() !== null) return wakeAnswer("restarting");
      wake = this.store.openWake();
    } else if (this.store.showLessWakesToday(now) >= HOST.showLessWakesPerDay) {
      return wakeAnswer("asleep");
    } else {
      wake = await this.startEngine(ports, "prewake", now);
    }
    if (wake !== null) await this.probe(ports, wake);
    // The awaits above let other events in, the alarm among them (M6's second review): answer with the engine's
    // state as it is now, not as the probe found it. A wake stopped or drained meanwhile is restarting, and one
    // whose container exited meanwhile is asleep.
    return wakeAnswer(this.engineState(ports, this.store.openWake()));
  }

  // GET /api/v1/engine/stats: from the stats copy; never a wake, never show traffic (Section 9, D23).

  private async stats(ports: EnginePorts, now: number): Promise<Response> {
    const wake = this.statsWake(ports);
    if (wake === null) return engineAsleep();
    const copy = this.statsCopy(wake);
    const lastShowRequest = this.lastShowRequest(wake);
    const showActive = lastShowRequest !== null && now - lastShowRequest <= HOST.statsShowWindowMs;
    if (copy === null || (showActive && now - copy.atMs >= HOST.statsRefreshMs)) await this.refreshStats(ports, wake);
    // The await let other events in (M6's reviews): answer on the wake as it is now.
    const current = this.statsWake(ports);
    const fresh = current !== null && current.id === wake.id ? this.statsCopy(current) : null;
    if (current === null || fresh === null) return engineAsleep();
    return json(200, {
      engine: this.engineState(ports, current),
      runningShows: fresh.runningShows,
      stats: fresh.stats,
      ageMs: Math.max(0, Date.now() - fresh.atMs),
    });
  }

  /**
   * The wake `/engine/stats` answers for: open, ready, with its container running and no stop in progress. From the
   * stop signal to the container's exit (up to 10 s) the view gets `engine_asleep`, as after the exit, and the
   * engine, which is shutting down, is asked for no report (M6's third review; tested).
   */
  private statsWake(ports: EnginePorts): WakeRow | null {
    const wake = this.store.openWake();
    return ports.running() && wake !== null && wake.readyMs !== null && this.stopping() === null ? wake : null;
  }

  /**
   * Refreshes the stats copy for `/engine/stats`: "at most every 5 s" (Section 9). A good read makes a copy that lasts
   * 5 s; added after M6's third review, one read at a time, which every request that comes meanwhile waits for (five
   * views polling at once read five reports), and no read within 5 s of one that failed began (the copy does not get
   * newer then, and every poll read again). In memory: no read outlives this instance.
   */
  private refreshStats(ports: EnginePorts, wake: WakeRow): Promise<void> {
    const now = Date.now();
    const last = this.statsRefresh;
    if (last !== null && last.wakeId === wake.id) {
      if (last.running !== null) return last.running;
      if (last.failed && now - last.startedMs < HOST.statsRefreshMs) return Promise.resolve();
    }
    const refresh: StatsRefresh = { wakeId: wake.id, startedMs: now, running: null, failed: false };
    const running = this.readReport(ports, wake, "stats")
      .then((report) => {
        refresh.failed = report === null;
      }, (error: unknown) => {
        refresh.failed = true;
        throw error;
      })
      .finally(() => {
        refresh.running = null;
      });
    refresh.running = running;
    this.statsRefresh = refresh;
    return running;
  }

  // POST /api/v1/shows: the only show request that may wake the engine (D22).

  private async createShow(ports: EnginePorts, request: Request, now: number): Promise<Response> {
    const visitor = request.headers.get(VISITOR_HEADER);
    if (visitor === null) return invalidRequest("The request has no visitor.");
    const key = request.headers.get(IDEMPOTENCY_KEY_HEADER) ?? "";
    if (budgetState(this.awakeToday(now)) !== "open") return this.closed(now);
    const limited = this.visitorLimit(visitor, key, now);
    if (limited !== null) return limited;
    if (this.stopping() !== null || this.drain() !== null) return engineRestarting();
    let wake = this.store.openWake();
    if (!ports.running() || wake === null) wake = await this.startEngine(ports, "show", now);
    if (!(await this.probe(ports, wake))) return engineWaking();
    // The awaits above let other events in, the alarm and other Joins among them (M6's reviews): check everything
    // again, then count the request as on its way with nothing in between, so a stop decided from here on knows of
    // it, one decided meanwhile refuses it, and another Join of the same visitor counts it.
    const at = Date.now();
    if (budgetState(this.awakeToday(at)) !== "open") return this.closed(at);
    const limitedNow = this.visitorLimit(visitor, key, at);
    if (limitedNow !== null) return limitedNow;
    if (this.stopping() !== null || this.drain() !== null) return engineRestarting();
    if (!ports.running() || this.store.openWake()?.id !== wake.id) return engineWaking();
    // D23: the 10-minute rule counts show requests only.
    this.store.set(KEY.lastShowRequest, String(at));
    const join: Join = { visitor, key, wakeId: wake.id, sinceMs: at, lostAtEvent: null };
    this.joins.push(join);
    try {
      this.creating++;
      this.creationEvents++;
      let sent: Forwarded;
      try {
        sent = await this.forward(ports, wake, request);
      } finally {
        this.creating--;
        this.creationEvents++;
      }
      // A Join whose answer is lost goes on counting against the visitor (M6's third review) while its container runs:
      // a report asked from here on lists its show if the engine made it before it answered. If the container exited
      // meanwhile, its wake is closed and nothing would settle it; as at that close, it no longer counts.
      const forwardEnded = this.creationEvents;
      const markLost = (): void => {
        if (this.openNow(ports, wake) !== null) join.lostAtEvent = forwardEnded;
      };
      const answer = sent.response;
      if (!sent.answered) {
        // No answer came: the engine may have made the show (the connection broke after it, or the 30 s ran out).
        markLost();
        return answer;
      }
      if (answer.status !== 201) return answer;
      let text: string | null = null;
      let readError: unknown = null;
      try {
        text = await answer.text();
      } catch (error) {
        readError = error;
      }
      const showId = text === null ? null : showIdOf(text);
      if (showId === null) {
        // The engine made a show whose id the object cannot read: as lost.
        markLost();
        if (text !== null) return apiResponse(201, answer.headers, text);
        const errorId = crypto.randomUUID();
        console.error(`engine host: the answer to a new show broke off: error ${errorId}: ${describe(readError)}`);
        return internalError(errorId);
      }
      // Count the show against the visitor (Section 4): a new show, or one whose earlier answer was lost, which a retry
      // with the same key gets replayed (M6's third review; before it, a replay was never counted). A show counted
      // already is not counted again. A 201 read after the container exited (a crash, or a stop the engine finished
      // the request through): the show ended with its container (M6's review).
      const ended = this.store.openWake()?.id === wake.id ? null : (this.store.wake(wake.id)?.endedMs ?? Date.now());
      this.store.countShow(showId, visitor, Date.now(), ended);
      this.store.markShowRan(wake.id);
      // The visitor's Joins with this key whose answers were lost made this show, if any: it is counted now.
      this.dropJoins((other) => other.lostAtEvent !== null && other.visitor === visitor && other.key === key);
      return apiResponse(201, answer.headers, text ?? "");
    } finally {
      // Only now that its show is counted (or none was made) does the request stop counting as on its way; one whose
      // answer was lost goes on counting until the object knows whether its show was made.
      if (join.lostAtEvent === null) this.dropJoins((other) => other === join);
    }
  }

  // Every other show route: passed to a ready engine, never a wake (Section 5).

  private async showRequest(ports: EnginePorts, request: Request, now: number): Promise<Response> {
    const wake = this.store.openWake();
    const stopping = this.stopping();
    if (!ports.running() || wake === null || wake.readyMs === null || stopping !== null) {
      // While asleep a show route finds no show; after a budget stop, the box office is closed.
      if (stopping?.reason === "budget" || budgetState(this.awakeToday(now)) !== "open") return this.closed(now);
      return showNotFound();
    }
    this.store.set(KEY.lastShowRequest, String(Date.now()));
    return (await this.forward(ports, wake, request)).response;
  }

  /**
   * The request as the engine gets it: allowlisted headers plus `X-Engine-Api` (Section 5, Versioning). Not answered
   * when the connection failed or the 30 s ran out.
   */
  private async forward(ports: EnginePorts, wake: WakeRow, request: Request): Promise<Forwarded> {
    const url = new URL(request.url);
    const body = request.method === "POST" ? await request.arrayBuffer() : null;
    const extra: Record<string, string> = { [ENGINE_API_HEADER]: ENGINE_API_VERSION };
    const visitor = request.headers.get(VISITOR_HEADER);
    if (visitor !== null) extra[VISITOR_HEADER] = visitor;
    let answer: Response;
    try {
      answer = await ports.api(allowlistedRequest(`${url.pathname}${url.search}`, request.method, request.headers, body, extra));
    } catch (error) {
      const errorId = crypto.randomUUID();
      console.error(`engine host: the engine did not answer: error ${errorId}: ${describe(error)}`);
      return { response: internalError(errorId), answered: false };
    }
    if (answer.status === 503) {
      // An engine that speaks another API version answers engine_restarting: drain and restart it (beginDrain drains
      // nothing if this wake's container exited while the request was on its way).
      const text = await answer.text();
      if (problemCode(text) === "engine_restarting") this.beginDrain(ports, wake, "api_version", Date.now());
      return { response: apiResponse(503, answer.headers, text), answered: true };
    }
    return { response: apiResponse(answer.status, answer.headers, answer.body), answered: true };
  }

  // The alarm (Section 9): its body in try/finally, and while a container runs the finally always sets the
  // next alarm, whatever the body threw. An error still propagates, so the platform retries as well.

  override async alarm(): Promise<void> {
    try {
      await this.tick();
    } finally {
      await this.armAlarm();
    }
  }

  private async tick(): Promise<void> {
    const ports = this.ports;
    if (ports === null) return;
    const now = Date.now();
    this.settleGone(ports, now);
    const wake = this.store.openWake();
    if (wake === null || !ports.running()) return;
    this.store.markSeen(wake.id, now);
    const stopping = this.stopping();
    if (stopping !== null) {
      if (now - stopping.sinceMs >= HOST.stopGraceMs) {
        console.log("engine host: the engine still runs 10 s after its stop signal: destroying the container");
        await ports.destroy();
      }
      return;
    }
    if (wake.readyMs === null) {
      if (await this.probe(ports, wake)) return;
      // The probe's await let other events in (M6's second review): a Join's own probe may have found the engine
      // ready meanwhile (stopping it as not ready gave that Join 201, then 404), or the container may have exited
      // and its wake closed (a stop decided then left a stop with no wake, and every Join was refused). So decide
      // on the wake as it is now, at the time it is now, or not at all. A wake that is ready now is judged by the
      // rules for a ready engine, which take idleness from a report only: the next alarm reads one.
      const current = this.openNow(ports, wake);
      if (current === null) return;
      const at = Date.now();
      const reason = decideStop(this.stopInput(current, at, this.awakeToday(at), null));
      if (reason !== null) await this.stop(ports, current, reason, at);
      return;
    }
    if (budgetState(this.awakeToday(now)) === "stop") {
      await this.stop(ports, wake, "budget", now);
      return;
    }
    if (now - wake.startedMs >= HOST.uptimeDrainMs) this.beginDrain(ports, wake, "uptime", now);
    // After a failed report the alarm reads the next one a minute later (Section 9, item 3). An alarm that runs sooner,
    // one planned for a stop that needs no report or one a request or a retry set, decides those stops without a read,
    // and the next alarm is the minute's (nextAlarmAt). M6's fifth review: such a stop can be put off before its alarm
    // runs (a show request puts off the 10-minute rule; 00:00 UTC cancels the budget's stop), and that alarm then read a
    // report, which counted, a second after the failed one: three failed reads in 61 s stopped the engine under a show
    // made meanwhile (201, then 404).
    const failedAt = this.failedReports() > 0 ? this.failedReportAt() : null;
    if (failedAt !== null && now - failedAt < HOST.alarmAwakeMs) {
      const reason = decideStop(this.stopInput(wake, now, this.awakeToday(now), null));
      if (reason !== null) await this.stop(ports, wake, reason, now);
      return;
    }
    await this.checkImage(ports, wake);
    // A Join on its way to the engine when the report is asked for, or one that starts or ends while it is read,
    // may have made a show the report does not list (M6's review): one on its way now, or a start or an end since.
    const eventsBefore = this.creationEvents;
    const report = await this.readReport(ports, wake, "alarm");
    const showMayBeStarting = this.creating > 0 || this.creationEvents !== eventsBefore;
    // As above: nothing to decide for a wake whose container exited during the awaits. Closing it ended its shows
    // and cleared its values, the last show request among them, so the 10-minute rule counted from the wake's start.
    const current = this.openNow(ports, wake);
    if (current === null) return;
    const later = Date.now();
    const reason = decideStop(this.stopInput(current, later, this.awakeToday(later), report, showMayBeStarting));
    if (reason !== null) await this.stop(ports, current, reason, later);
  }

  private stopInput(wake: WakeRow, now: number, awake: number, report: ReportFacts | null, showMayBeStarting = false) {
    return {
      now,
      wakeStartedMs: wake.startedMs,
      readyMs: wake.readyMs,
      awakeTodayMs: awake,
      lastShowRequestMs: this.lastShowRequest(wake),
      failedReports: this.failedReports(),
      report,
      drainSinceMs: this.drain()?.sinceMs ?? null,
      showMayBeStarting,
    };
  }

  /** Sets the next alarm while a container runs; asleep, no alarm is needed. */
  private async armAlarm(): Promise<void> {
    const ports = this.ports;
    if (ports === null || !ports.running()) return;
    const now = Date.now();
    let at: number;
    try {
      at = this.alarmTime(ports, now);
    } catch (error) {
      console.error(`engine host: the next alarm's time failed: ${describe(error)}`);
      at = now + HOST.alarmWakingMs;
    }
    await this.ctx.storage.setAlarm(at);
  }

  private alarmTime(ports: EnginePorts, now: number): number {
    const wake = this.store.openWake();
    if (wake === null || !ports.running()) return now + HOST.alarmAwakeMs;
    const copy = this.statsCopy(wake);
    return nextAlarmAt({
      now,
      wakeStartedMs: wake.startedMs,
      readyMs: wake.readyMs,
      awakeTodayMs: this.awakeToday(now),
      lastShowRequestMs: this.lastShowRequest(wake),
      lastReport: copy,
      // After a failed read the next is a minute after it, whatever the copy projected (M6's fourth and fifth reviews).
      failedReports: this.failedReports(),
      failedReportAtMs: this.failedReportAt(),
      drainSinceMs: this.drain()?.sinceMs ?? null,
      stoppingSinceMs: this.stopping()?.sinceMs ?? null,
    });
  }

  // Waking, readiness and the engine report.

  private async startEngine(ports: EnginePorts, kind: WakeKind, now: number): Promise<WakeRow> {
    this.store.prune(now);
    // start() and the wake's row with no await between them, so two requests cannot both start one.
    ports.start();
    const wake = this.store.insertWake(kind, now);
    this.clearWakeState();
    this.watch(wake.id);
    console.log(`engine host: waking the engine (${kind === "prewake" ? "early wake" : "for a show"})`);
    // D23's last layer; the alarm and the engine report decide the stop before it.
    await ports.setInactivityTimeout(HOST.inactivityTimeoutMs)
      .catch((error: unknown) => console.error(`engine host: setInactivityTimeout failed: ${describe(error)}`));
    await this.ctx.storage.setAlarm(now + HOST.alarmWakingMs);
    return wake;
  }

  /** Whether the engine is ready: a 200 from readiness on the management port (D37); `running` is not enough. */
  private async probe(ports: EnginePorts, wake: WakeRow): Promise<boolean> {
    if (wake.readyMs !== null) return true;
    let ready = false;
    try {
      const response = await ports.management("/actuator/health/readiness");
      ready = response.status === 200;
      await response.body?.cancel();
    } catch {
      ready = false;
    }
    if (!ready) return false;
    const now = Date.now();
    const current = this.store.openWake();
    // A wake stopped while this probe waited (its 90 s ran out) is not ready, nor a measured wake (M6's review).
    if (current !== null && current.id === wake.id && current.readyMs === null && this.stopping() === null) {
      this.store.markReady(wake.id, now);
      console.log(`engine host: the engine is ready, ${now - wake.startedMs} ms after the start call`);
      await this.ctx.storage.setAlarm(this.alarmTime(ports, now));
    }
    return true;
  }

  /**
   * Reads the engine report: refreshes the stats copy and the visitors' show times, and settles the Joins whose answers
   * were lost before it was asked; or, read by the alarm, counts a failure. Null if it failed, or if the wake's
   * container exited while it was read.
   *
   * The alarm's rule of three failed reports in a row counts the alarm's own reads, a minute apart (Section 9). A
   * failed refresh of the stats copy is not one of them (M6's third review): the engineer view asks for one every 5 s
   * while a show runs, and two failed polls and one failed alarm report stopped the engine under running shows. A good
   * report, whoever read it, still starts the count again: the engine did report.
   */
  private async readReport(ports: EnginePorts, wake: WakeRow, reader: ReportReader): Promise<EngineReport | null> {
    const askedAt = Date.now();
    const askedAtEvent = this.creationEvents;
    let report: EngineReport | null = null;
    let failure: unknown = null;
    try {
      const response = await ports.management("/actuator/engine");
      if (response.status !== 200) {
        await response.body?.cancel();
        throw new Error(`the engine report answered ${response.status}`);
      }
      report = parseReport(await response.json());
    } catch (error) {
      failure = error;
    }
    // The awaits above let other events in (M6's second review). If the container exited meanwhile, closing its wake
    // ended its shows and cleared the wake's values: a report of it (answered before the exit), or its failure, may
    // not write them again. Such a report re-opened the shows the exit had ended, so they counted as running for good.
    if (this.openNow(ports, wake) === null) return null;
    if (report === null) {
      // A failed refresh of the stats copy changes nothing and logs nothing: the alarm's next read counts and logs.
      if (reader !== "alarm") return null;
      const failed = this.failedReports() + 1;
      this.store.set(KEY.failedReports, String(failed));
      this.store.set(KEY.failedReportAt, String(Date.now()));
      console.warn(`engine host: the engine report failed (${failed} in a row): ${describe(failure)}`);
      return null;
    }
    const now = Date.now();
    this.store.set(KEY.failedReports, "0");
    this.store.set(KEY.failedReportAt, null);
    const copy: StatsCopy = {
      wakeId: wake.id,
      atMs: now,
      runningShows: report.runningShows,
      idleForMs: report.idleForMs,
      showRanSinceStart: report.showRanSinceStart,
      stats: report.stats,
    };
    this.store.setJson(KEY.stats, copy);
    if (report.showRanSinceStart) this.store.markShowRan(wake.id);
    const ended = this.store.applyReportedShows(report.shows, report.endedShows, now, askedAt);
    // A Join of this wake whose answer was lost before this report was asked is settled: if the engine made its show,
    // the report lists it (running, or ended in the last 10 minutes), and it was counted just now.
    this.dropJoins((join) => join.lostAtEvent !== null && join.wakeId === wake.id && join.lostAtEvent <= askedAtEvent);
    for (let i = 0; i < ended; i++) console.log(`engine host: a show ended (${report.runningShows} running)`);
    if (report.apiVersion !== Number(ENGINE_API_VERSION)) this.beginDrain(ports, wake, "api_version", now);
    return report;
  }

  /** Section 9: a deploy that changes the image drains the running container. */
  private async checkImage(ports: EnginePorts, wake: WakeRow): Promise<void> {
    const current = ports.currentImage();
    if (current === null) return;
    try {
      const running = await ports.runningImage();
      if (running !== null && running !== current) this.beginDrain(ports, wake, "new_image", Date.now());
    } catch (error) {
      console.warn(`engine host: inspect() failed: ${describe(error)}`);
    }
  }

  /**
   * The wake as it is now, if it is still the open one and its container still runs; null if the container exited
   * (and its wake closed, or will) since `wake` was read. What acts after an await decides on this (M6's second
   * review).
   */
  private openNow(ports: EnginePorts, wake: WakeRow): WakeRow | null {
    if (!ports.running()) return null;
    const current = this.store.openWake();
    return current !== null && current.id === wake.id ? current : null;
  }

  // Draining and stopping (Section 9).

  /**
   * No new shows on this container; the alarm stops it once no show has run for the drain's grace. Callers may come
   * from an await (a forwarded request, the report, inspect()): a wake whose container exited meanwhile is not
   * drained, since the drain would outlive it and refuse every Join while the engine sleeps (M6's second review).
   */
  private beginDrain(ports: EnginePorts, wake: WakeRow, reason: Drain["reason"], now: number): void {
    if (this.drain() !== null || this.openNow(ports, wake) === null) return;
    this.store.setJson(KEY.drain, { wakeId: wake.id, sinceMs: now, reason } satisfies Drain);
    console.log(`engine host: draining the engine (${DRAIN_WORDS[reason]}): no new shows`);
  }

  /** `signal(15)`, then `destroy()` from the alarm if the container still runs 10 s later. */
  private async stop(ports: EnginePorts, wake: WakeRow, reason: StopReason, now: number): Promise<void> {
    if (this.stopping() !== null) return;
    this.store.setJson(KEY.stopping, { wakeId: wake.id, sinceMs: now, reason } satisfies Stopping);
    this.store.setStopReason(wake.id, reason);
    console.log(`engine host: stopping the engine: ${STOP_WORDS[reason]}`);
    ports.signal(15);
    await this.ctx.storage.setAlarm(now + HOST.stopGraceMs);
  }

  /** `monitor()`: when the container exits, close its awake interval and return to asleep (Section 9). */
  private watch(wakeId: number): void {
    const ports = this.ports;
    if (ports === null || this.watching === wakeId) return;
    this.watching = wakeId;
    ports.monitor().then(
      () => this.exited(wakeId, "exited"),
      (error: unknown) => this.exited(wakeId, `exited: ${describe(error)}`),
    );
  }

  private exited(wakeId: number, outcome: string): void {
    if (this.watching === wakeId) this.watching = null;
    const wake = this.store.openWake();
    if (wake === null || wake.id !== wakeId) return;
    this.closeWake(wake, Date.now(), outcome);
  }

  /**
   * A container that is gone though no `monitor()` said so (this object was evicted or redeployed while it
   * stopped): its interval ends when it was last seen, plus at most the platform's inactivity timeout,
   * which stops a container that long after the last request this object handled.
   */
  private settleGone(ports: EnginePorts, now: number): void {
    const wake = this.store.openWake();
    if (wake === null || ports.running()) return;
    this.closeWake(wake, Math.min(now, wake.seenMs + HOST.inactivityTimeoutMs), "found stopped");
  }

  private closeWake(wake: WakeRow, endedMs: number, outcome: string): void {
    const stopping = this.stopping();
    this.store.closeWake(wake.id, endedMs, outcome);
    this.store.endRunningShows(endedMs);
    this.clearWakeState();
    // A Join of this wake whose answer was lost no longer counts: a show it may have made ended with the container,
    // and its visitor never got it. (A 201 that did reach the object counts, ended then: M6's review.)
    this.dropJoins((join) => join.lostAtEvent !== null && join.wakeId === wake.id);
    const awakeS = Math.round((endedMs - wake.startedMs) / 1000);
    const why = stopping !== null ? `, stopped: ${STOP_WORDS[stopping.reason]}` : "";
    console.log(`engine host: the engine has stopped (${outcome}${why}), awake ${awakeS} s`);
  }

  private clearWakeState(): void {
    for (const key of Object.values(KEY)) this.store.set(key, null);
  }

  // Limits and answers.

  /**
   * D25: 10 shows in the last hour, and 30 minutes of shows today (UTC), per visitor. The visitor's other Joins that
   * may have made a show not counted yet (on their way, or with their answer lost) count as shows running since they
   * were forwarded (M6's second and third reviews): one per key, since the engine makes at most one show per key, and
   * none for this request's own key.
   *
   * A refusal's `Retry-After` is the earliest it may end (M6's fourth review). With 10 counted shows, when the oldest of
   * them leaves the hour. With fewer, Joins not counted yet tip the count, and the object learns whether they made shows
   * within about a minute (a report the alarm asks for, a minute apart while awake; a Join on its way is answered within
   * 30 s): if none did, the visitor may start again then, so at most a minute, or sooner if a counted show leaves the
   * hour first; if one did, the retry is told when the hour frees. It gave the counted shows' time even then, up to an
   * hour, for a refusal that a lost Join that made no show kept for about a minute. The day's refusal follows the same
   * rule, its `reopensAt` too: 00:00 UTC once the show time no report can take back uses up the 30 minutes, else at most
   * a minute (or 00:00 UTC, if sooner). Since M6's fifth review that time counts a show still open only up to when it was
   * last known to run: the engine may have ended it since, which the alarm's next report says, and until then the object
   * counts it as running. A visitor who finished a show near their 30 minutes and tapped Play again before that report
   * was told 00:00 UTC, though a Join after it got 201. Since its sixth review an ended show too counts only up to when
   * it is known to have run, taken from the asking of reports, never from an answer's arrival
   * (`HostStore.applyReportedShows`), since a report whose answer comes back sooner can move its end earlier. Until that
   * end is final, it is known to run until a little before it (by the report's round trip), so a visitor whose count
   * passes 30 minutes by less than that is told a minute at each try meanwhile.
   */
  private visitorLimit(visitor: string, key: string, now: number): Response | null {
    const starts = this.store.visitorShowStarts(visitor, now - TIME.HOUR);
    const pending = new Map<string, number>();
    for (const join of this.joins) {
      if (join.visitor !== visitor || join.key === key) continue;
      pending.set(join.key, Math.min(pending.get(join.key) ?? join.sinceMs, join.sinceMs));
    }
    const limit = HOST.visitorShowsPerHour;
    const shows = starts.length + pending.size;
    if (shows >= limit) {
      // The shows leave the hour oldest first, and those not counted yet are the newest.
      const freeAt = starts.length >= limit
        ? (starts[starts.length - limit] ?? now) + TIME.HOUR
        : Math.min((starts[shows - limit] ?? now) + TIME.HOUR, now + HOST.alarmAwakeMs);
      return visitorHourlyLimit(limit, Math.max(1, Math.ceil((freeAt - now) / 1000)));
    }
    let showMs = this.store.visitorShowMsToday(visitor, now);
    for (const sinceMs of pending.values()) showMs += overlapToday(sinceMs, now, now);
    if (showMs >= HOST.visitorShowMsPerDay) {
      // As the hour's: 00:00 UTC once the show time no report can take back uses up the day, else at most a minute.
      const nextDay = nextDayStartMs(now);
      const knownMs = this.store.visitorKnownShowMsToday(visitor, now);
      const reopens = knownMs >= HOST.visitorShowMsPerDay ? nextDay : Math.min(nextDay, now + HOST.alarmAwakeMs);
      return visitorDailyLimit(HOST.visitorShowMsPerDay / TIME.MINUTE, new Date(reopens).toISOString(),
        Math.max(1, Math.ceil((reopens - now) / 1000)));
    }
    return null;
  }

  private closed(now: number): Response {
    const reopens = nextDayStartMs(now);
    return closedForToday(new Date(reopens).toISOString(), Math.max(1, Math.ceil((reopens - now) / 1000)));
  }

  private engineState(ports: EnginePorts, wake: WakeRow | null): EngineState {
    if (!ports.running() || wake === null) return "asleep";
    if (this.stopping() !== null) return "restarting";
    if (wake.readyMs === null) return "waking";
    return this.drain() !== null ? "restarting" : "ready";
  }

  private awakeToday(now: number): number {
    return awakeTodayMs(this.store.intervalsToday(now), now);
  }

  private stopping(): Stopping | null {
    return this.store.getJson<Stopping>(KEY.stopping);
  }

  private drain(): Drain | null {
    return this.store.getJson<Drain>(KEY.drain);
  }

  private failedReports(): number {
    return Number(this.store.get(KEY.failedReports) ?? "0");
  }

  /** When the alarm's last failed report failed, or null (none since the last good one, or none stored). */
  private failedReportAt(): number | null {
    const value = this.store.get(KEY.failedReportAt);
    return value === null ? null : Number(value);
  }

  private lastShowRequest(wake: WakeRow): number | null {
    const value = this.store.get(KEY.lastShowRequest);
    if (value === null) return null;
    const at = Number(value);
    return at >= wake.startedMs ? at : null;
  }

  private statsCopy(wake: WakeRow): StatsCopy | null {
    const copy = this.store.getJson<StatsCopy>(KEY.stats);
    return copy !== null && copy.wakeId === wake.id ? copy : null;
  }

  private dropJoins(drop: (join: Join) => boolean): void {
    this.joins = this.joins.filter((join) => !drop(join));
  }
}

/**
 * `POST /wake`'s answer for the engine's state (Section 5, As built in M6): 202 while waking, 200 otherwise, with
 * `prewake` true only while a wake is on (waking or ready).
 */
function wakeAnswer(engine: EngineState): Response {
  if (engine === "waking") return json(202, { engine, prewake: true });
  return json(200, { engine, prewake: engine === "ready" });
}

function randomSalt(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  return [...bytes].map((byte) => byte.toString(16).padStart(2, "0")).join("");
}

function showIdOf(text: string): string | null {
  try {
    const body = JSON.parse(text) as { showId?: unknown };
    return typeof body.showId === "string" ? body.showId : null;
  } catch {
    return null;
  }
}

function problemCode(text: string): string | null {
  try {
    const body = JSON.parse(text) as { code?: unknown };
    return typeof body.code === "string" ? body.code : null;
  } catch {
    return null;
  }
}

function describe(error: unknown): string {
  if (typeof error === "object" && error !== null && "exitCode" in error) {
    return `exit code ${String((error as { exitCode: unknown }).exitCode)}`;
  }
  return error instanceof Error ? error.message : String(error);
}
