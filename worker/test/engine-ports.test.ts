// One container-port interface, two transports (Section 13): which one the Durable Object takes, and how
// each reaches the engine's API on port 8080 and its management server on port 8081 (D37).

import { createServer, type Server } from "node:http";
import type { AddressInfo } from "node:net";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { API_PORT, ContainerPorts, HttpPorts, MANAGEMENT_PORT, enginePorts, memoryFlag } from "../src/engine-ports";

const DEV_URLS = { ENGINE_URL: "http://localhost:18080", ENGINE_MGMT_URL: "http://localhost:8081" };
const IMAGE = "registry.test/seat-rush/engine@sha256:1111";

interface Seen {
  port: number;
  method: string;
  url: string;
  headers: Record<string, string>;
  body: string;
  timeout: boolean;
}

/** A `ctx.container` that records what each port is asked. */
function recordingContainer() {
  const seen: Seen[] = [];
  const starts: unknown[] = [];
  const container = {
    running: false,
    images: { engine: IMAGE } as Record<string, string>,
    start(options: unknown) {
      starts.push(options);
      container.running = true;
    },
    monitor: () => Promise.resolve(),
    signal: () => undefined,
    destroy: () => Promise.resolve(),
    setInactivityTimeout: () => Promise.resolve(),
    inspect: () => Promise.resolve({ labels: {}, image: IMAGE }),
    getTcpPort(port: number) {
      return {
        async fetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response> {
          const request = new Request(input, init);
          seen.push({ port, method: request.method, url: request.url, headers: Object.fromEntries(request.headers),
            body: await request.text(), timeout: init?.signal instanceof AbortSignal });
          return new Response("{}", { status: 200 });
        },
      };
    },
  };
  return { container, seen, starts };
}

describe("choosing the transport", () => {
  it("takes the container when there is one, even with ENGINE_URL set; else HTTP; else refuses", () => {
    const { container } = recordingContainer();
    expect(enginePorts(container as unknown as Container, DEV_URLS).kind).toBe("container");
    expect(enginePorts(container as unknown as Container, {}).kind).toBe("container");
    expect(enginePorts(undefined, DEV_URLS).kind).toBe("http");
    expect(() => enginePorts(undefined, { ENGINE_URL: DEV_URLS.ENGINE_URL })).toThrow();
    expect(() => enginePorts(undefined, {})).toThrow();
  });
});

describe("ctx.container (production)", () => {
  it("starts the basic instance with no internet, from the image named engine", () => {
    const { container, starts } = recordingContainer();
    const ports = new ContainerPorts(container as unknown as Container);
    expect(ports.currentImage()).toBe(IMAGE);
    ports.start();
    expect(starts).toEqual([{ image: IMAGE, instance: "basic", enableInternet: false }]);
    expect(ports.running()).toBe(true);
    const bare = recordingContainer();
    bare.container.images = {};
    expect(() => new ContainerPorts(bare.container as unknown as Container).start()).toThrow(/no image/);
    expect(bare.starts).toHaveLength(0);
  });

  it("sends API requests to port 8080 and management reads to port 8081, each with a timeout", async () => {
    const { container, seen } = recordingContainer();
    const ports = new ContainerPorts(container as unknown as Container);
    expect([API_PORT, MANAGEMENT_PORT]).toEqual([8080, 8081]);
    await ports.api(new Request("http://engine/api/v1/shows/00000000-0000-4000-8000-000000000001/holds", {
      method: "POST", headers: { "content-type": "application/json", "x-engine-api": "1" }, body: '{"seat":"A1"}' }));
    await ports.management("/actuator/engine");
    expect(seen).toEqual([
      { port: 8080, method: "POST", url: "http://engine/api/v1/shows/00000000-0000-4000-8000-000000000001/holds",
        headers: { "content-type": "application/json", "x-engine-api": "1" }, body: '{"seat":"A1"}', timeout: true },
      { port: 8081, method: "GET", url: "http://engine/actuator/engine", headers: {}, body: "", timeout: true },
    ]);
    expect(await ports.runningImage()).toBe(IMAGE);
  });
});

describe("HTTP to ENGINE_URL and ENGINE_MGMT_URL (local development)", () => {
  const api: Seen[] = [];
  const management: Seen[] = [];
  const servers: Server[] = [];
  let apiUrl = "";
  let managementUrl = "";

  async function listen(into: Seen[], port: number): Promise<string> {
    const server = createServer((request, response) => {
      const chunks: Buffer[] = [];
      request.on("data", (chunk: Buffer) => chunks.push(chunk));
      request.on("end", () => {
        const headers: Record<string, string> = {};
        for (const [name, value] of Object.entries(request.headers)) {
          if (["content-type", "idempotency-key", "x-engine-api", "x-visitor", "authorization"].includes(name)) {
            headers[name] = String(value);
          }
        }
        into.push({ port, method: request.method ?? "", url: request.url ?? "", headers,
          body: Buffer.concat(chunks).toString("utf8"), timeout: false });
        response.writeHead(200, { "Content-Type": "application/json" }).end('{"ok":true}');
      });
    });
    servers.push(server);
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    return `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  }

  beforeAll(async () => {
    apiUrl = await listen(api, 8080);
    managementUrl = await listen(management, 8081);
  });

  afterAll(async () => {
    await Promise.all(servers.map((server) => new Promise((resolve) => server.close(resolve))));
  });

  it("forwards the API request as it is, and reads the management paths, each from its own address", async () => {
    const ports = new HttpPorts(apiUrl, managementUrl);
    const answer = await ports.api(new Request("http://engine/api/v1/shows/00000000-0000-4000-8000-000000000001/state?since=7", {
      headers: { "x-engine-api": "1", "x-visitor": "v".repeat(64), authorization: "Bearer t" } }));
    expect(await answer.json()).toEqual({ ok: true });
    await ports.api(new Request("http://engine/api/v1/shows", { method: "POST",
      headers: { "content-type": "application/json", "idempotency-key": "k-1", "x-engine-api": "1", "x-visitor": "v".repeat(64) },
      body: "{}" }));
    await ports.management("/actuator/health/readiness");
    expect(api).toEqual([
      { port: 8080, method: "GET", url: "/api/v1/shows/00000000-0000-4000-8000-000000000001/state?since=7",
        headers: { "x-engine-api": "1", "x-visitor": "v".repeat(64), authorization: "Bearer t" }, body: "", timeout: false },
      { port: 8080, method: "POST", url: "/api/v1/shows",
        headers: { "content-type": "application/json", "idempotency-key": "k-1", "x-engine-api": "1", "x-visitor": "v".repeat(64) },
        body: "{}", timeout: false },
    ]);
    expect(management.map((entry) => `${entry.method} ${entry.url}`)).toEqual(["GET /actuator/health/readiness"]);
  });

  it("only believes it starts and stops the engine: neither reaches it", async () => {
    const before = api.length + management.length;
    const ports = new HttpPorts(apiUrl, managementUrl);
    expect(ports.running()).toBe(false);
    ports.start();
    expect(ports.running()).toBe(true);
    const exited = ports.monitor();
    ports.signal();
    await expect(exited).resolves.toBeUndefined();
    expect(ports.running()).toBe(false);
    ports.start();
    const again = ports.monitor();
    await ports.destroy();
    await expect(again).resolves.toBeUndefined();
    expect(ports.currentImage()).toBeNull();
    expect(await ports.runningImage()).toBeNull();
    expect(api.length + management.length).toBe(before);
  });

  it("keeps its belief in the flag it is given, so a new instance on the same flag sees the engine running", async () => {
    const flag = memoryFlag();
    const first = new HttpPorts(apiUrl, managementUrl, flag);
    expect(first.running()).toBe(false);
    await expect(first.monitor()).resolves.toBeUndefined();
    first.start();
    const second = new HttpPorts(apiUrl, managementUrl, flag);
    expect(second.running()).toBe(true);
    let settled = false;
    const exited = second.monitor().then(() => {
      settled = true;
    });
    await new Promise((resolve) => setImmediate(resolve));
    expect(settled).toBe(false);
    second.signal();
    await exited;
    expect(settled).toBe(true);
    expect(first.running()).toBe(false);
  });
});
