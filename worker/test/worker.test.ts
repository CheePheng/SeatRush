// The Worker (Sections 4, 10 and 11): what it refuses itself, before any Durable Object call; what it
// forwards (the allowlist, the visitor hash, no address or location data); the day's salt fetched once per
// isolate; the rate limits; and the headers of every API answer.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetDaySalt } from "../src/salt";
import { importSalt, ipKey, visitorHash } from "../src/visitor";
import { FakeNamespace, HOUR, ORIGIN, T0, setNow, workerHarness } from "./support/fakes";

const SHOW = "/api/v1/shows/00000000-0000-4000-8000-000000000001";

beforeEach(() => {
  vi.useFakeTimers({ toFake: ["Date"] });
  setNow(T0);
  forgetDaySalt();
});
afterEach(() => vi.useRealTimers());

async function body(response: Response): Promise<Record<string, unknown>> {
  return (await response.json()) as Record<string, unknown>;
}

describe("refusals answered in the Worker, before any Durable Object call", () => {
  it("a foreign Origin on a POST gets 403 forbidden_origin", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    const response = await worker.fetch("POST", "/api/v1/shows", { origin: "https://elsewhere.example" });
    expect(response.status).toBe(403);
    expect(response.headers.get("content-type")).toBe("application/problem+json");
    expect((await body(response)).code).toBe("forbidden_origin");
    expect(namespace.touched).toBe(false);
  });

  it("so does a POST with no Origin, or the portfolio's origin", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    expect((await worker.fetch("POST", `${SHOW}/skip`, { origin: null })).status).toBe(403);
    expect((await worker.fetch("POST", "/api/v1/wake", { origin: "https://portfolio.doctorwilddoctorwild.workers.dev" })).status)
      .toBe(403);
    expect((await worker.fetch("POST", "/api/v1/wake", { origin: "null" })).status).toBe(403);
    expect(namespace.touched).toBe(false);
  });

  it("a path outside the routing table gets 404, the load-test routes included", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    for (const path of ["/api/v1/test/crowds", "/api/v1/test/crowds/00000000-0000-4000-8000-000000000001/buyers",
      "/api/v1/nothing", "/api", "/api/v2/status", "/api/v1/shows/not-a-uuid/state", `${SHOW}/state/extra`,
      "/api/v1/shows/00000000-0000-4000-8000-00000000000A/state", "/api/v1//status"]) {
      const response = await worker.fetch("POST", path);
      expect(response.status, path).toBe(404);
      expect(await body(response), path).toEqual({ type: "about:blank", title: "Not Found", status: 404 });
    }
    expect(namespace.touched).toBe(false);
  });

  it("a method the path does not take gets 405 with Allow, OPTIONS included", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    const options = await worker.fetch("OPTIONS", "/api/v1/shows");
    expect(options.status).toBe(405);
    expect(options.headers.get("allow")).toBe("POST");
    expect((await worker.fetch("GET", "/api/v1/shows")).status).toBe(405);
    expect((await worker.fetch("POST", "/api/v1/status")).headers.get("allow")).toBe("GET");
    expect((await worker.fetch("DELETE", `${SHOW}/state`)).status).toBe(405);
    expect(namespace.touched).toBe(false);
  });

  it("a body over 2 KB gets 400 invalid_request, by Content-Length or by reading it", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    const big = JSON.stringify({ pad: "x".repeat(2_100) });
    const declared = await worker.fetch("POST", `${SHOW}/holds`, { body: big });
    expect(declared.status).toBe(400);
    expect((await body(declared)).code).toBe("invalid_request");
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(big.slice(0, 1_500)));
        controller.enqueue(new TextEncoder().encode(big.slice(1_500)));
        controller.close();
      },
    });
    const streamed = await worker.fetch("POST", `${SHOW}/holds`, { body: stream });
    expect(streamed.status).toBe(400);
    expect(namespace.touched).toBe(false);
  });

  it("a body of exactly 2 KB passes", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    const exact = JSON.stringify({ pad: "x".repeat(2_048 - 10) });
    expect(exact.length).toBe(2_048);
    expect((await worker.fetch("POST", `${SHOW}/holds`, { body: exact })).status).toBe(200);
    expect(namespace.fetched).toHaveLength(1);
  });

  it("a POST body that is not JSON gets 400 invalid_request; an empty one passes", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    const form = await worker.fetch("POST", `${SHOW}/away`, {
      headers: { "Content-Type": "application/x-www-form-urlencoded" }, body: "a=1" });
    expect(form.status).toBe(400);
    expect((await body(form)).code).toBe("invalid_request");
    expect((await worker.fetch("POST", `${SHOW}/away`, { headers: { "Content-Type": "text/plain" }, body: "{}" })).status)
      .toBe(400);
    expect(namespace.touched).toBe(false);
    const empty = await worker.fetch("POST", `${SHOW}/away`, { headers: { "Content-Type": "text/plain" }, body: "" });
    expect(empty.status).toBe(200);
    const charset = await worker.fetch("POST", `${SHOW}/away`,
      { headers: { "Content-Type": "application/json; charset=utf-8" }, body: "{}" });
    expect(charset.status).toBe(200);
  });
});

describe("what is forwarded", () => {
  it("carries no CF-Connecting-IP, X-Forwarded-For or cf data: only the allowlisted headers and X-Visitor", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    const incoming = new Request(`${ORIGIN}${SHOW}/payments?since=3&debug=1`, {
      method: "POST",
      headers: {
        Origin: ORIGIN,
        "Content-Type": "application/json",
        Authorization: "Bearer buyer.mac",
        "Idempotency-Key": "4f1c-key",
        "CF-Connecting-IP": "203.0.113.7",
        "X-Forwarded-For": "203.0.113.7, 10.0.0.1",
        "X-Real-IP": "203.0.113.7",
        "True-Client-IP": "203.0.113.7",
        "CF-IPCountry": "XX",
        "CF-Ray": "8f00000000000000-SIN",
        Cookie: "a=b",
        "User-Agent": "test",
        Referer: "https://portfolio.doctorwilddoctorwild.workers.dev/",
        "X-Visitor": "chosen-by-the-visitor",
        "X-Engine-Api": "1",
        "X-Pretend-Bank-Scenario": "answer-late",
      },
      body: JSON.stringify({ holdId: "00000000-0000-4000-8000-000000000002", amountCoins: 48 }),
    });
    Object.defineProperty(incoming, "cf", { value: { country: "XX", city: "Example City", latitude: "0.0" } });
    const { default: entry } = await import("../src/index");
    const response = await entry.fetch(incoming, worker.env);
    expect(response.status).toBe(200);

    expect(namespace.fetched).toHaveLength(1);
    const forwarded = namespace.fetched[0] as Request;
    expect([...forwarded.headers.keys()].sort()).toEqual(["authorization", "content-type", "idempotency-key", "x-visitor"]);
    for (const name of ["cf-connecting-ip", "x-forwarded-for", "x-real-ip", "true-client-ip", "cf-ipcountry", "cf-ray",
      "cookie", "user-agent", "referer", "origin", "x-engine-api", "x-pretend-bank-scenario"]) {
      expect(forwarded.headers.has(name), name).toBe(false);
    }
    expect((forwarded as unknown as { cf?: unknown }).cf).toBeUndefined();
    expect(forwarded.method).toBe("POST");
    expect(new URL(forwarded.url).pathname).toBe(`${SHOW}/payments`);
    expect(new URL(forwarded.url).search).toBe("");
    expect(await forwarded.text()).toBe(JSON.stringify({ holdId: "00000000-0000-4000-8000-000000000002", amountCoins: 48 }));
    expect(forwarded.headers.get("authorization")).toBe("Bearer buyer.mac");
    expect(forwarded.headers.get("idempotency-key")).toBe("4f1c-key");

    // X-Visitor is the day's salted hash of the address, never the visitor's own value or the address.
    const expected = await visitorHash(await importSalt(namespace.salt), ipKey("203.0.113.7"));
    expect(forwarded.headers.get("x-visitor")).toBe(expected);
    expect(JSON.stringify([...forwarded.headers])).not.toContain("203.0.113.7");
  });

  it("passes the state's since, and no other query parameter", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    await worker.fetch("GET", `${SHOW}/state?since=1842&ip=1&since2=3`);
    const forwarded = namespace.fetched[0] as Request;
    expect(new URL(forwarded.url).search).toBe("?since=1842");
    expect(forwarded.body).toBeNull();
  });

  it("keys a visitor's IPv6 addresses by their /64", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    await worker.fetch("GET", "/api/v1/status", { ip: "2001:db8:abcd:12::1" });
    await worker.fetch("GET", "/api/v1/status", { ip: "2001:db8:abcd:12:aaaa:bbbb:cccc:dddd" });
    await worker.fetch("GET", "/api/v1/status", { ip: "2001:db8:abcd:13::1" });
    const visitors = namespace.fetched.map((request) => request.headers.get("x-visitor"));
    expect(visitors[0]).toBe(visitors[1]);
    expect(visitors[2]).not.toBe(visitors[0]);
  });

  it("answers with the API headers and only the engine headers the game needs, and no CORS header", async () => {
    const namespace = new FakeNamespace();
    namespace.answer = () => new Response('{"ok":true}', {
      status: 201,
      headers: { "Content-Type": "application/json", "Idempotency-Replayed": "true", "Retry-After": "3",
        "Set-Cookie": "a=b", Server: "engine", "Access-Control-Allow-Origin": "*", "X-Debug": "1" },
    });
    const worker = workerHarness(namespace);
    const response = await worker.fetch("POST", "/api/v1/shows", { headers: { "Idempotency-Key": "k" } });
    expect(response.status).toBe(201);
    expect(Object.fromEntries(response.headers)).toEqual({
      "cache-control": "no-store",
      "content-type": "application/json",
      "cross-origin-resource-policy": "same-origin",
      "idempotency-replayed": "true",
      "retry-after": "3",
      "x-content-type-options": "nosniff",
    });
    const refused = await worker.fetch("POST", "/api/v1/shows", { origin: "https://elsewhere.example" });
    expect(refused.headers.get("cache-control")).toBe("no-store");
    expect(refused.headers.get("x-content-type-options")).toBe("nosniff");
    expect(refused.headers.get("cross-origin-resource-policy")).toBe("same-origin");
    expect([...refused.headers.keys()].some((name) => name.startsWith("access-control"))).toBe(false);
  });

  it("serves every path outside /api from the static assets, without the Durable Object", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    const response = await worker.fetch("GET", "/");
    expect(await response.text()).toBe("asset");
    expect(namespace.touched).toBe(false);
  });
});

describe("the day's salt", () => {
  it("is fetched from the Durable Object once per isolate, and again on the next UTC day", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    await Promise.all([
      worker.fetch("GET", "/api/v1/status"),
      worker.fetch("GET", "/api/v1/status", { ip: "198.51.100.9" }),
      worker.fetch("POST", "/api/v1/wake"),
    ]);
    for (let i = 0; i < 5; i++) await worker.fetch("GET", "/api/v1/status");
    expect(namespace.saltCalls).toBe(1);
    const before = namespace.fetched.at(-1)?.headers.get("x-visitor");

    setNow(Date.UTC(2026, 11, 5, 0, 0, 0));
    namespace.salt = "salt-of-the-next-day";
    await worker.fetch("GET", "/api/v1/status");
    await worker.fetch("GET", "/api/v1/status");
    expect(namespace.saltCalls).toBe(2);
    expect(namespace.fetched.at(-1)?.headers.get("x-visitor")).not.toBe(before);
  });

  it("keeps no salt of another day (a fetch across 00:00 UTC)", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    const real = namespace.get.bind(namespace);
    namespace.get = (id: unknown, options?: unknown) => {
      const stub = real(id, options) as { daySalt: () => Promise<{ day: string; salt: string }> };
      return { ...stub, daySalt: async () => ({ ...(await stub.daySalt()), day: "2026-12-05" }) };
    };
    expect((await worker.fetch("GET", "/api/v1/status")).status).toBe(200);
    expect((await worker.fetch("GET", "/api/v1/status")).status).toBe(200);
    expect(namespace.saltCalls).toBe(2);
  });

  it("is asked for again after a failed fetch", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    const real = namespace.get.bind(namespace);
    let fail = true;
    namespace.get = (id: unknown, options?: unknown) => {
      const stub = real(id, options) as { daySalt: () => Promise<unknown> };
      if (!fail) return stub;
      return { ...stub, daySalt: () => Promise.reject(new Error("overloaded (test)")) };
    };
    expect((await worker.fetch("GET", "/api/v1/status")).status).toBe(500);
    fail = false;
    expect((await worker.fetch("GET", "/api/v1/status")).status).toBe(200);
    setNow(T0 + HOUR);
    expect((await worker.fetch("GET", "/api/v1/status")).status).toBe(200);
    expect(namespace.saltCalls).toBe(1);
  });
});

describe("the rate limits (Section 10)", () => {
  it("refuses an API request over the visitor's limit with 429 rate_limited, without forwarding it", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace, { api: 3, startsPerVisitor: 5, startsGlobal: 60 });
    for (let i = 0; i < 3; i++) expect((await worker.fetch("GET", "/api/v1/status")).status).toBe(200);
    const refused = await worker.fetch("GET", "/api/v1/status");
    expect(refused.status).toBe(429);
    expect(refused.headers.get("retry-after")).toBe("60");
    expect(await body(refused)).toMatchObject({ code: "rate_limited", retryAfterSeconds: 60 });
    expect(namespace.fetched).toHaveLength(3);
    // Another address has its own limit.
    expect((await worker.fetch("GET", "/api/v1/status", { ip: "198.51.100.9" })).status).toBe(200);
  });

  it("gives POST /wake and POST /shows their own per-visitor limit, before the shared one", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace, { api: 240, startsPerVisitor: 2, startsGlobal: 60 });
    expect((await worker.fetch("POST", "/api/v1/wake")).status).toBe(200);
    expect((await worker.fetch("POST", "/api/v1/shows")).status).toBe(200);
    expect((await worker.fetch("POST", "/api/v1/shows")).status).toBe(429);
    expect((await worker.fetch("POST", "/api/v1/wake")).status).toBe(429);
    // A poll is not a start.
    expect((await worker.fetch("GET", `${SHOW}/state`)).status).toBe(200);
    // The refused starts never reached the shared limit.
    expect(worker.limits.startsGlobal.keys).toEqual(["all", "all"]);
    expect(worker.limits.startsPerVisitor.keys).toHaveLength(4);
  });

  it("refuses starts over the shared limit, whoever sends them", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace, { api: 240, startsPerVisitor: 5, startsGlobal: 2 });
    expect((await worker.fetch("POST", "/api/v1/shows", { ip: "198.51.100.1" })).status).toBe(200);
    expect((await worker.fetch("POST", "/api/v1/shows", { ip: "198.51.100.2" })).status).toBe(200);
    expect((await worker.fetch("POST", "/api/v1/shows", { ip: "198.51.100.3" })).status).toBe(429);
    expect(namespace.fetched).toHaveLength(2);
  });

  it("keys the limits by the visitor hash, never by the address", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    await worker.fetch("POST", "/api/v1/shows", { ip: "203.0.113.7" });
    const keys = [...worker.limits.api.keys, ...worker.limits.startsPerVisitor.keys];
    expect(keys.every((key) => /^[0-9a-f]{64}$/.test(key))).toBe(true);
  });
});
