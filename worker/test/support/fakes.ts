// Fakes for the Worker's tests: the engine as the Durable Object sees it through its two ports (the
// engine report and readiness of Section 9, a small part of Section 5's API), a container over it (the
// `ctx.container` calls EngineHost makes), the Durable Object's storage with its alarm, the namespace, the
// rate limiters, and harnesses that put them together. Time is Vitest's fake Date (setNow), so minutes of
// show time and alarms run in milliseconds.

import { vi } from "vitest";
import { utcDay } from "../../src/days";
import { EngineHost } from "../../src/engine-host";
import type { Env } from "../../src/env";
import worker from "../../src/index";
import { forgetDaySalt } from "../../src/salt";
import { sqlStorage, type TestSql } from "./sql";

/** 2026-12-04 08:00:00 UTC. */
export const T0 = Date.UTC(2026, 11, 4, 8, 0, 0);
export const SECOND = 1_000;
export const MINUTE = 60_000;
export const HOUR = 3_600_000;

export const VISITOR_A = "a".repeat(64);
export const VISITOR_B = "b".repeat(64);

export function setNow(ms: number): void {
  vi.setSystemTime(ms);
}

/** Lets promise callbacks run (a container's exit reaching monitor()). */
export function flush(): Promise<void> {
  return new Promise((resolve) => setImmediate(resolve));
}

const json = (status: number, body: unknown, headers: Record<string, string> = {}): Response =>
  new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": status >= 400 ? "application/problem+json" : "application/json", ...headers },
  });

interface FakeShow {
  readonly visitor: string | null;
  readonly createdAt: number;
  endedAt: number | null;
}

/** The engine behind the container's ports, as far as the Durable Object can see it. */
export class FakeEngine {
  bootedAt: number | null = null;
  readyAfterMs = 3 * SECOND;
  neverReady = false;
  /** The API version it speaks: it answers 503 engine_restarting to any other X-Engine-Api. */
  apiVersion = 1;
  reportMode: "ok" | "error" | "throw" | "garbage" = "ok";
  /** A show ends by itself this long after it was created (null: when the test ends it). */
  showMs: number | null = null;
  /** A show that never ends, whatever showMs says (an engine that wrongly reports one running). */
  stuck = false;
  /** Whether its report lists the shows ended in the last 10 minutes (false: an engine from before M6's review). */
  listsEndedShows = true;
  /** Whether POST /shows answers 503 server_full instead of creating a show (the show cap, D15). */
  full = false;
  readonly shows = new Map<string, FakeShow>();
  lastEndedAt: number | null = null;
  readonly apiRequests: Request[] = [];
  readonly managementPaths: string[] = [];
  private readonly keys = new Map<string, string>();
  private counter = 0;

  boot(at: number): void {
    this.bootedAt = at;
    this.shows.clear();
    this.keys.clear();
    this.lastEndedAt = null;
  }

  halt(): void {
    this.bootedAt = null;
  }

  createShow(visitor: string | null, at: number): string {
    this.counter++;
    const showId = `00000000-0000-4000-8000-${String(this.counter).padStart(12, "0")}`;
    this.shows.set(showId, { visitor, createdAt: at, endedAt: null });
    return showId;
  }

  endShow(showId: string, at: number): void {
    const show = this.shows.get(showId);
    if (!show || show.endedAt !== null) return;
    show.endedAt = at;
    this.lastEndedAt = at;
  }

  private settle(now: number): void {
    if (this.showMs === null || this.stuck) return;
    for (const [showId, show] of this.shows) {
      if (show.endedAt === null && now - show.createdAt >= this.showMs) this.endShow(showId, show.createdAt + this.showMs);
    }
  }

  report(now: number): unknown {
    const booted = this.bootedAt ?? now;
    const running = [...this.shows].filter(([, show]) => show.endedAt === null);
    const ended = [...this.shows].flatMap(([showId, show]) =>
      show.endedAt !== null && now - show.endedAt < 10 * MINUTE
        ? [{ showId, visitor: show.visitor, ranForMs: show.endedAt - show.createdAt, endedForMs: now - show.endedAt }]
        : []);
    return {
      apiVersion: this.apiVersion,
      runningShows: running.length,
      idleForMs: running.length > 0 ? 0 : now - (this.lastEndedAt ?? booted),
      showRanSinceStart: this.shows.size > 0,
      shows: running.map(([showId, show]) => ({ showId, visitor: show.visitor, runningForMs: now - show.createdAt })),
      ...(this.listsEndedShows ? { endedShows: ended } : {}),
      stats: {
        uptimeMs: now - booted,
        showsStarted: this.shows.size,
        showsEnded: this.shows.size - running.length,
        buyers: 3001 * this.shows.size,
        secondTicketsRefused: 0,
        seatRequests: 10,
        seatRequestP95Ms: 2,
        runtime: { processors: 1, parallelism: 2, maxHeapMiB: 256, collectors: ["Serial"] },
      },
    };
  }

  async handle(port: number, request: Request): Promise<Response> {
    if (this.bootedAt === null) throw new TypeError("connection refused (test: the container is not running)");
    const now = Date.now();
    this.settle(now);
    const url = new URL(request.url);
    if (port === 8081) {
      this.managementPaths.push(url.pathname);
      if (url.pathname === "/actuator/health/readiness") {
        if (this.neverReady || now < this.bootedAt + this.readyAfterMs) {
          throw new TypeError("connection refused (test: the engine is still starting)");
        }
        return json(200, { status: "UP" });
      }
      if (url.pathname === "/actuator/engine") {
        if (this.reportMode === "throw") throw new TypeError("connection reset (test)");
        if (this.reportMode === "error") return json(500, { status: 500 });
        if (this.reportMode === "garbage") return json(200, { nope: true });
        return json(200, this.report(now));
      }
      return json(404, { status: 404 });
    }
    if (port === 8080) return this.api(request, url, now);
    throw new TypeError(`no port ${port} (test)`);
  }

  private async api(request: Request, url: URL, now: number): Promise<Response> {
    this.apiRequests.push(request.clone());
    if (request.headers.get("x-engine-api") !== String(this.apiVersion)) {
      return json(503, { type: "/api/v1/problems/engine_restarting", title: "Engine restarting", status: 503,
        detail: "another version", code: "engine_restarting", retryAfterSeconds: 10 }, { "Retry-After": "10" });
    }
    const path = url.pathname;
    if (request.method === "POST" && path === "/api/v1/shows") {
      if (this.full) {
        return json(503, { type: "/api/v1/problems/server_full", title: "Server full", status: 503,
          detail: "2 shows running, at most 2", code: "server_full", running: 2, max: 2, retryAfterSeconds: 10 },
        { "Retry-After": "10" });
      }
      const key = request.headers.get("idempotency-key") ?? "";
      const known = this.keys.get(key);
      const showId = known ?? this.createShow(request.headers.get("x-visitor"), now);
      this.keys.set(key, showId);
      return json(201, { showId, buyerId: showId, buyerToken: `${showId}.mac`, seed: 1, settingsVersion: 1,
        state: { cursor: 0, phase: "doors" } }, known ? { "Idempotency-Replayed": "true" } : {});
    }
    const show = /^\/api\/v1\/shows\/([0-9a-f-]{36})\/(.+)$/.exec(path);
    if (show) {
      const showId = show[1] ?? "";
      if (!this.shows.has(showId)) {
        return json(404, { type: "/api/v1/problems/show_not_found", title: "Show not found", status: 404,
          detail: "No such show.", code: "show_not_found" });
      }
      if (show[2] === "leave") this.endShow(showId, now);
      return json(200, { cursor: 1, phase: this.shows.get(showId)?.endedAt === null ? "queue" : "ended" },
        { "Set-Cookie": "engine=1", Server: "fake-engine" });
    }
    return json(404, { type: "about:blank", title: "Not Found", status: 404 });
  }
}

/** `ctx.container` over a FakeEngine. */
export class FakeContainer {
  running = false;
  images: Record<string, string> = { engine: "registry.test/seat-rush/engine@sha256:1111" };
  startedImage: string | null = null;
  readonly starts: unknown[] = [];
  readonly signals: number[] = [];
  destroys = 0;
  /** How many times monitor() was called (each EngineHost instance watches the container once). */
  monitors = 0;
  readonly inactivityTimeouts: number[] = [];
  /** Whether SIGTERM stops it (false: only destroy() does). */
  exitsOnSignal = true;
  signalThrows: Error | null = null;
  private exit: { resolve: () => void; reject: (error: unknown) => void } | null = null;
  private exited: Promise<void> = Promise.resolve();

  constructor(readonly engine: FakeEngine) {}

  start(options?: { image?: string }): void {
    if (this.running) throw new Error("the container is already running (test)");
    this.starts.push(options);
    this.running = true;
    this.startedImage = options?.image ?? null;
    this.engine.boot(Date.now());
    this.exited = new Promise((resolve, reject) => {
      this.exit = { resolve, reject };
    });
    this.exited.catch(() => undefined);
  }

  monitor(): Promise<void> {
    this.monitors++;
    return this.exited;
  }

  signal(signo: number): void {
    if (this.signalThrows) throw this.signalThrows;
    this.signals.push(signo);
    if (this.exitsOnSignal) this.stopNow(0);
  }

  destroy(): Promise<void> {
    this.destroys++;
    this.stopNow(0);
    return Promise.resolve();
  }

  /** The container exits (a crash when the code is not 0). */
  stopNow(code: number): void {
    if (!this.running) return;
    this.running = false;
    this.engine.halt();
    const exit = this.exit;
    this.exit = null;
    if (code === 0) exit?.resolve();
    else exit?.reject(Object.assign(new Error(`exit ${code}`), { exitCode: code }));
  }

  getTcpPort(port: number): { fetch: (input: RequestInfo | URL, init?: RequestInit) => Promise<Response> } {
    return { fetch: (input, init) => this.engine.handle(port, new Request(input, init)) };
  }

  setInactivityTimeout(ms: number): Promise<void> {
    this.inactivityTimeouts.push(ms);
    return Promise.resolve();
  }

  inspect(): Promise<{ labels: Record<string, string>; image: string | null } | null> {
    return Promise.resolve(this.running ? { labels: {}, image: this.startedImage } : null);
  }
}

/** `ctx.storage`: the SQLite and the one alarm. */
export class FakeStorage {
  readonly sql: TestSql = sqlStorage();
  alarmAt: number | null = null;

  getAlarm(): Promise<number | null> {
    return Promise.resolve(this.alarmAt);
  }

  setAlarm(at: number | Date): Promise<void> {
    this.alarmAt = typeof at === "number" ? at : at.getTime();
    return Promise.resolve();
  }

  deleteAlarm(): Promise<void> {
    this.alarmAt = null;
    return Promise.resolve();
  }
}

export class FakeRateLimit {
  readonly keys: string[] = [];
  private readonly counts = new Map<string, number>();

  constructor(readonly perKey: number) {}

  limit({ key }: { key: string }): Promise<{ success: boolean }> {
    this.keys.push(key);
    const count = (this.counts.get(key) ?? 0) + 1;
    this.counts.set(key, count);
    return Promise.resolve({ success: count <= this.perKey });
  }
}

export interface HostHarness {
  host: EngineHost;
  readonly storage: FakeStorage;
  readonly container: FakeContainer;
  readonly engine: FakeEngine;
  /** A request as the Worker forwards it (an allowlisted request with X-Visitor). */
  request(method: "GET" | "POST", path: string, options?: { visitor?: string; key?: string; body?: string;
    headers?: Record<string, string> }): Promise<Response>;
  /** Runs every alarm due up to `until`, in order, then sets the clock to `until`. Returns how many ran. */
  advanceTo(until: number): Promise<number>;
  /** Errors the alarm handler threw while advancing. */
  readonly alarmErrors: unknown[];
  /** A new EngineHost on the same storage and container (an eviction or a deploy). */
  restart(): Promise<EngineHost>;
}

/**
 * An EngineHost with a fake container and real SQLite, at T0 unless the clock is set. With
 * `transport: "http"` it has no container, as in wrangler.dev.jsonc: it reaches an engine that is
 * already running (booted a minute earlier) at ENGINE_URL and ENGINE_MGMT_URL, through a stubbed fetch
 * (undo it with vi.unstubAllGlobals()). `env` adds bindings (COLO_TRACE_URL, M9).
 */
export async function hostHarness(options: { transport?: "container" | "http"; env?: Partial<Env> } = {}):
  Promise<HostHarness> {
  const engine = new FakeEngine();
  const container = new FakeContainer(engine);
  const storage = new FakeStorage();
  const http = options.transport === "http";
  const env = { ...(http ? { ENGINE_URL: "http://localhost:18080", ENGINE_MGMT_URL: "http://localhost:8081" } : {}),
    ...options.env } as Env;
  if (http) {
    engine.boot(Date.now() - MINUTE);
    vi.stubGlobal("fetch", (input: RequestInfo | URL, init?: RequestInit) => {
      const request = new Request(input, init);
      const port = new URL(request.url).port;
      if (port === "8081") return engine.handle(8081, request);
      if (port === "18080") return engine.handle(8080, request);
      return Promise.reject(new TypeError(`nothing listens on port ${port} (test)`));
    });
  }
  const alarmErrors: unknown[] = [];
  const make = async (): Promise<EngineHost> => {
    let ready: Promise<unknown> = Promise.resolve();
    const ctx = {
      storage,
      container: http ? undefined : container,
      blockConcurrencyWhile: (callback: () => Promise<unknown>) => {
        ready = callback();
        return ready;
      },
      waitUntil: () => undefined,
    } as unknown as DurableObjectState;
    const host = new EngineHost(ctx, env);
    await ready;
    return host;
  };
  const harness: HostHarness = {
    host: await make(),
    storage,
    container,
    engine,
    alarmErrors,
    async request(method, path, options = {}) {
      const headers: Record<string, string> = { "x-visitor": options.visitor ?? VISITOR_A, ...options.headers };
      if (method === "POST") {
        headers["content-type"] = "application/json";
        headers["idempotency-key"] = options.key ?? crypto.randomUUID();
      }
      const response = await harness.host.fetch(new Request(`http://engine${path}`,
        { method, headers, body: method === "POST" ? (options.body ?? "{}") : null }));
      await flush();
      return response;
    },
    async advanceTo(until) {
      let runs = 0;
      for (;;) {
        const at = storage.alarmAt;
        if (at === null || at > until) break;
        setNow(Math.max(at, Date.now()));
        storage.alarmAt = null;
        try {
          await harness.host.alarm();
        } catch (error) {
          alarmErrors.push(error);
        }
        await flush();
        if (++runs > 100_000) throw new Error("the alarm ran 100,000 times");
      }
      setNow(Math.max(until, Date.now()));
      return runs;
    },
    async restart() {
      harness.host = await make();
      await flush();
      return harness.host;
    },
  };
  return harness;
}

/** A request to a container port, held by holdPort until the test lets it go. */
export interface HeldRequest {
  /** Settles once the matching request has reached the hold. */
  readonly reached: Promise<void>;
  release(): void;
}

/**
 * Holds the first request to a container port that `matches`, so a test can run the alarm or another request
 * while the Durable Object awaits it (its input gate is open during a fetch to the container). "answer-first":
 * the engine answers at once, with its state at that moment, and the answer reaches the object on release (a
 * report read before a show existed). "hold-first": the request reaches the engine only on release (an engine
 * still creating a show). Written after M6's review, whose test file has its own copy (gatePort).
 */
export function holdPort(h: HostHarness, port: number, matches: (url: URL, method: string) => boolean,
  mode: "answer-first" | "hold-first"): HeldRequest {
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
        if (mode === "answer-first") {
          const answer = await inner.fetch(request);
          reach();
          await released;
          return answer;
        }
        reach();
        await released;
        return inner.fetch(request);
      },
    };
  };
  return { reached, release: () => release() };
}

export const isEngineReport = (url: URL): boolean => url.pathname === "/actuator/engine";
export const isReadiness = (url: URL): boolean => url.pathname === "/actuator/health/readiness";
export const isJoin = (url: URL, method: string): boolean => method === "POST" && url.pathname === "/api/v1/shows";

/** A namespace whose stub records what reaches it; no Durable Object behind it. */
export class FakeNamespace {
  readonly idFromNameCalls: string[] = [];
  readonly getCalls: { id: unknown; options: unknown }[] = [];
  readonly fetched: Request[] = [];
  saltCalls = 0;
  salt = "salt-of-the-day";
  answer: (request: Request) => Response | Promise<Response> = () => json(200, { ok: true });

  /** Whether anything reached the Durable Object, or even asked for it. */
  get touched(): boolean {
    return this.idFromNameCalls.length + this.getCalls.length + this.fetched.length + this.saltCalls > 0;
  }

  idFromName(name: string): unknown {
    this.idFromNameCalls.push(name);
    return { name };
  }

  get(id: unknown, options?: unknown): unknown {
    this.getCalls.push({ id, options });
    return {
      fetch: async (request: Request) => {
        this.fetched.push(request);
        return this.answer(request);
      },
      daySalt: async () => {
        this.saltCalls++;
        return { day: utcDay(Date.now()), salt: this.salt };
      },
    };
  }
}

export interface WorkerHarness {
  readonly env: Env;
  readonly limits: { api: FakeRateLimit; startsPerVisitor: FakeRateLimit; startsGlobal: FakeRateLimit };
  /** A visitor's request to the Worker at its public origin. */
  fetch(method: string, path: string, init?: { headers?: Record<string, string>; body?: BodyInit | null;
    origin?: string | null; ip?: string }): Promise<Response>;
}

export const ORIGIN = "https://seat-rush.example.workers.dev";

/** The Worker with the given namespace (a FakeNamespace, or a real EngineHost behind a stub). */
export function workerHarness(namespace: unknown, limits = { api: 240, startsPerVisitor: 5, startsGlobal: 60 }): WorkerHarness {
  forgetDaySalt();
  const fakes = {
    api: new FakeRateLimit(limits.api),
    startsPerVisitor: new FakeRateLimit(limits.startsPerVisitor),
    startsGlobal: new FakeRateLimit(limits.startsGlobal),
  };
  const env = {
    ENGINE: namespace,
    ASSETS: { fetch: () => Promise.resolve(new Response("asset")) },
    API_PER_VISITOR: fakes.api,
    STARTS_PER_VISITOR: fakes.startsPerVisitor,
    STARTS_GLOBAL: fakes.startsGlobal,
  } as unknown as Env;
  return {
    env,
    limits: fakes,
    async fetch(method, path, init = {}) {
      const headers: Record<string, string> = { "CF-Connecting-IP": init.ip ?? "203.0.113.7", ...init.headers };
      if (method === "POST" && init.origin !== null) headers.Origin = init.origin ?? ORIGIN;
      if (method === "POST" && !("Content-Type" in headers)) headers["Content-Type"] = "application/json";
      const body = init.body === undefined ? (method === "POST" ? "{}" : null) : init.body;
      const response = await worker.fetch(new Request(`${ORIGIN}${path}`, { method, headers, body,
        ...(body instanceof ReadableStream ? { duplex: "half" } : {}) } as RequestInit), env);
      await flush();
      return response;
    },
  };
}

/** A namespace whose stub is a real EngineHost (Worker and Durable Object together). */
export function hostNamespace(harness: HostHarness): unknown {
  return {
    idFromName: (name: string) => ({ name }),
    get: () => ({
      fetch: (request: Request) => harness.host.fetch(request),
      daySalt: async () => harness.host.daySalt(),
    }),
  };
}
