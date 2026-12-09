// Every number the Worker and the Durable Object decide by (ARCHITECTURE.md Sections 9 to 11, D22 to
// D25). The show's own numbers (seats, bots, timings, show caps) stay in shared/show-settings.json,
// which the engine reads strictly; these are the host's, and GET /api/v1/status publishes the ones the
// page shows (Appendix A, "For engineers": the limits that keep the bill bounded).

const SECOND = 1_000;
const MINUTE = 60 * SECOND;
const HOUR = 60 * MINUTE;

export const HOST = {
  /**
   * D24: from this much awake time in a UTC day, no new wakes or shows (`503 closed_for_today`). 40 minutes since
   * 2026-12-09 (2 h 50 min before), so that nothing is spent past the $5 plan (Section 10).
   */
  budgetClosesAtMs: 40 * MINUTE,
  /**
   * D24: at this much awake time in a UTC day, the container is stopped, whatever is running. 45 minutes since
   * 2026-12-09 (3 h before): 45 minutes and the 70 s stop lag, 31 times, are 23.9 hours a month, inside the 25 hours of
   * memory and CPU that the plan includes for one `basic` instance at full CPU (Section 10).
   */
  budgetStopsAtMs: 45 * MINUTE,
  /** D23: stop this long after the last show ended. */
  idleStopMs: 5 * MINUTE,
  /** D22, D23: stop this long after a wake that started no show is ready. */
  idleStopNoShowMs: 2 * MINUTE,
  /** D23: stop after this long with no request for a show, whatever the engine report says. */
  noShowRequestStopMs: 10 * MINUTE,
  /**
   * D23: stop after this many of the alarm's engine reports in a row fail, a minute apart (a stats refresh's failure is
   * not one; after a failed report the alarm reads again a minute later, host-rules.ts, nextAlarmAt, and an alarm that
   * runs sooner reads none, engine-host.ts, tick).
   */
  failedReportsStop: 3,
  /** Section 9: after this much continuous uptime, drain (no new shows) and restart. */
  uptimeDrainMs: 45 * MINUTE,
  /** Section 9: a drain stops the container once no show has run for `drainGraceMs`, or this long after it began. */
  drainMaxMs: 30 * MINUTE,
  /**
   * Section 9: "no show runs" for a drain means no show has run for this long (added after M6's review, a minute until
   * its second review). A show's result lives only as long as the container. The page of a show that ends while it is
   * visible polls within a second; a page hidden when its show ended polls again only when it is shown, which the
   * engine waits for up to the pause left, at most 3 minutes (D19's pause, `timers.awayLimitMs`; D21). So a drain
   * waits as long as that; `host-rules.test.ts` checks it against shared/show-settings.json.
   */
  drainGraceMs: 3 * MINUTE,
  /** Section 4, Wake: a wake that is not ready after this long is stopped and logged as failed. */
  wakeTimeoutMs: 90 * SECOND,
  /** Section 9: the alarm's period while waking (readiness probes). */
  alarmWakingMs: 2 * SECOND,
  /** Section 9: the alarm's period while awake (engine reports). */
  alarmAwakeMs: 60 * SECOND,
  /** Section 9: `signal(15)`, then `destroy()` if the container still runs this long after. */
  stopGraceMs: 10 * SECOND,
  /** D23: the platform's inactivity timeout, the last layer, set after every start. */
  inactivityTimeoutMs: 5 * MINUTE,
  /** Section 9: the stats copy is refreshed at most this often... */
  statsRefreshMs: 5 * SECOND,
  /** ...and only while some show has had a request within this window. */
  statsShowWindowMs: MINUTE,
  /** D22: after this many wakes that started no show in a UTC day, only Join wakes. */
  showLessWakesPerDay: 20,
  /** D25: shows per visitor in the last hour. */
  visitorShowsPerHour: 10,
  /** D25: show time per visitor in a UTC day. */
  visitorShowMsPerDay: 30 * MINUTE,
  /** Section 9: the typical wake is the median of this many latest wakes. */
  typicalWakeSample: 20,
  /** How long the Durable Object waits for the engine report or a readiness answer. */
  managementTimeoutMs: 5 * SECOND,
  /** How long the Durable Object waits for the engine's answer to a forwarded request. */
  apiTimeoutMs: 30 * SECOND,
  /** D4: the instance size, and the budget above is the one for this size (Section 10). */
  instance: "basic",
} as const;

/** `Retry-After` seconds for the refusals that carry one (Section 5, Errors). */
export const RETRY_SECONDS = {
  rateLimited: 60,
  waking: 2,
  restarting: 10,
  asleep: 60,
} as const;

/** The API version the Durable Object asks the engine for (`X-Engine-Api`, Section 5, Versioning). */
export const ENGINE_API_VERSION = "1";

/** Section 11: request bodies over this many bytes are refused in the Worker. */
export const MAX_BODY_BYTES = 2_048;

export const TIME = { SECOND, MINUTE, HOUR } as const;
