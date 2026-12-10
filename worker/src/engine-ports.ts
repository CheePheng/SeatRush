// One container-port interface, two transports (ARCHITECTURE.md Section 13, "This machine"):
// `ctx.container` in production, where the engine's API is port 8080 and its management server port 8081
// (D37); and plain HTTP to ENGINE_URL and ENGINE_MGMT_URL in local development, where wrangler cannot
// run a container without Docker and the engine runs by hand (`spring-boot:test-run`). Everything the
// Durable Object decides is the same over both; only these few calls differ.

import { INTERNAL_ORIGIN } from "./forward";
import { HOST } from "./settings";

export const API_PORT = 8080;
export const MANAGEMENT_PORT = 8081;

/** The image name the container starts from (`images.engine` in wrangler.live.jsonc). */
export const IMAGE_NAME = "engine";

export interface EnginePorts {
  readonly kind: "container" | "http";
  /** Whether the container runs. Not whether the engine is ready: readiness is probed. */
  running(): boolean;
  /** Starts the container; it returns before the engine is ready. */
  start(): void;
  /** Settles when the container exits (rejects on a non-zero exit). */
  monitor(): Promise<void>;
  setInactivityTimeout(ms: number): Promise<void>;
  signal(signo: number): void;
  destroy(): Promise<void>;
  /** The image the running container was started from, if the platform says. */
  runningImage(): Promise<string | null>;
  /** The image a start would use now. */
  currentImage(): string | null;
  /** A request to the engine's API port. */
  api(request: Request): Promise<Response>;
  /** A GET of a path on the engine's management port. */
  management(path: string): Promise<Response>;
}

/** Production: the Durable Object's own container (D3: `ctx.container`, no `@cloudflare/containers`). */
export class ContainerPorts implements EnginePorts {
  readonly kind = "container";

  constructor(private readonly container: Container) {}

  running(): boolean {
    return this.container.running;
  }

  start(): void {
    const image = this.currentImage();
    if (image === null) throw new Error(`no image named "${IMAGE_NAME}" in ctx.container.images`);
    // D4 and Section 11: the basic instance, and no way out to the internet.
    this.container.start({ image, instance: HOST.instance, enableInternet: false });
  }

  monitor(): Promise<void> {
    return this.container.monitor();
  }

  setInactivityTimeout(ms: number): Promise<void> {
    return this.container.setInactivityTimeout(ms);
  }

  signal(signo: number): void {
    this.container.signal(signo);
  }

  destroy(): Promise<void> {
    return this.container.destroy();
  }

  async runningImage(): Promise<string | null> {
    const info = await this.container.inspect();
    return info?.image ?? null;
  }

  currentImage(): string | null {
    return this.container.images[IMAGE_NAME] ?? null;
  }

  api(request: Request): Promise<Response> {
    return this.container.getTcpPort(API_PORT).fetch(request, { signal: AbortSignal.timeout(HOST.apiTimeoutMs) });
  }

  management(path: string): Promise<Response> {
    return this.container.getTcpPort(MANAGEMENT_PORT).fetch(`${INTERNAL_ORIGIN}${path}`,
      { signal: AbortSignal.timeout(HOST.managementTimeoutMs) });
  }
}

/**
 * Where the HTTP transport keeps whether it believes the engine runs. The Durable Object gives it a key
 * in its own SQLite: workerd evicts an idle object (M6 saw it under 40 s without a request in
 * `wrangler dev`), and a belief kept in memory would end with the instance, where Section 9 expects a
 * container's `running` to outlive it. The object's flag also lapses once the open wake was last seen
 * longer ago than the inactivity timeout, so a stopped `wrangler dev` leaves no belief behind.
 */
export interface RunningFlag {
  get(): boolean;
  set(running: boolean): void;
}

/** A flag in memory only (tests of the transport alone). */
export function memoryFlag(): RunningFlag {
  let running = false;
  return { get: () => running, set: (value) => { running = value; } };
}

/**
 * Local development: the engine at ENGINE_URL (API) and ENGINE_MGMT_URL (management), started by hand.
 * "Starting" and "stopping" only change what the Durable Object believes: it never starts or stops that
 * engine, so a stop here leaves its shows running, and a later wake finds them still there.
 */
export class HttpPorts implements EnginePorts {
  readonly kind = "http";

  private exit: (() => void) | null = null;

  private exited: Promise<void> | null = null;

  constructor(private readonly apiUrl: string, private readonly managementUrl: string,
    private readonly flag: RunningFlag = memoryFlag()) {}

  running(): boolean {
    return this.flag.get();
  }

  start(): void {
    this.flag.set(true);
    this.exit = null;
    this.exited = null;
  }

  /** Settles when this instance is told to stop the engine; at once if it is not running. */
  monitor(): Promise<void> {
    if (!this.running()) return Promise.resolve();
    this.exited ??= new Promise((resolve) => {
      this.exit = resolve;
    });
    return this.exited;
  }

  setInactivityTimeout(): Promise<void> {
    return Promise.resolve();
  }

  signal(): void {
    this.end();
  }

  destroy(): Promise<void> {
    this.end();
    return Promise.resolve();
  }

  private end(): void {
    this.flag.set(false);
    const exit = this.exit;
    this.exit = null;
    this.exited = null;
    exit?.();
  }

  runningImage(): Promise<string | null> {
    return Promise.resolve(null);
  }

  currentImage(): string | null {
    return null;
  }

  async api(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const body = request.method === "GET" || request.method === "HEAD" ? undefined : await request.arrayBuffer();
    return fetch(new URL(`${url.pathname}${url.search}`, this.apiUrl), {
      method: request.method,
      headers: request.headers,
      body,
      signal: AbortSignal.timeout(HOST.apiTimeoutMs),
    });
  }

  management(path: string): Promise<Response> {
    return fetch(new URL(path, this.managementUrl), { signal: AbortSignal.timeout(HOST.managementTimeoutMs) });
  }
}

/**
 * The transport for this Durable Object: its container when it has one (production always does, since
 * wrangler.live.jsonc gives the class a container), else HTTP when ENGINE_URL and ENGINE_MGMT_URL are set
 * (wrangler.dev.jsonc). A config with a container never uses ENGINE_URL, even if it is set.
 */
export function enginePorts(container: Container | undefined,
  env: { ENGINE_URL?: string; ENGINE_MGMT_URL?: string }, flag: RunningFlag = memoryFlag()): EnginePorts {
  if (container) return new ContainerPorts(container);
  if (env.ENGINE_URL && env.ENGINE_MGMT_URL) return new HttpPorts(env.ENGINE_URL, env.ENGINE_MGMT_URL, flag);
  throw new Error("This Durable Object has no container, and ENGINE_URL and ENGINE_MGMT_URL are not set.");
}
