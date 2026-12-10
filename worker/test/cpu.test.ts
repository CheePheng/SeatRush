// What a request and an alarm cost in CPU, which `limits.cpu_ms` is set from (Section 10, "Worker CPU").
// Measured in Node on the machine that runs the tests: the Worker's and the Durable Object's real code over
// the fakes, with process.cpuUsage() around many runs after a warm-up. Windows counts process CPU in
// 15.6 ms ticks, so only totals over many runs mean anything, and the mean wall time per run (fine-grained,
// and it includes the waits) is given beside it. workerd runs the same JavaScript on V8, with its own crypto
// and SQLite. The fakes' own work is inside the numbers, so they overstate the Worker's. The test keeps
// both configs' limit at least LIMIT_MARGIN times the dearest mean, CPU or wall.

import { readFileSync } from "node:fs";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetDaySalt } from "../src/salt";
import { SECOND, T0, hostHarness, hostNamespace, setNow, workerHarness } from "./support/fakes";

const RUNS = 1_000;
const WARMUP = 100;
const LIMIT_MARGIN = 20;
const UNLIMITED = { api: 1e9, startsPerVisitor: 1e9, startsGlobal: 1e9 };

function configuredCpuMs(file: string): number | null {
  const text = readFileSync(new URL(`../../${file}`, import.meta.url), "utf8");
  const match = /"cpu_ms"\s*:\s*(\d+)/.exec(text);
  return match ? Number(match[1]) : null;
}

interface Cost {
  /** CPU per run: process-wide (every thread of this test process), total over RUNS runs / RUNS. */
  readonly cpuMs: number;
  readonly wallMs: number;
  readonly maxWallMs: number;
}

async function measure(once: (i: number) => Promise<unknown>): Promise<Cost> {
  for (let i = 0; i < WARMUP; i++) await once(i);
  let maxWallMs = 0;
  const start = process.cpuUsage();
  const began = performance.now();
  for (let i = 0; i < RUNS; i++) {
    const at = performance.now();
    await once(WARMUP + i);
    maxWallMs = Math.max(maxWallMs, performance.now() - at);
  }
  const wallMs = (performance.now() - began) / RUNS;
  const used = process.cpuUsage(start);
  return { cpuMs: (used.user + used.system) / 1000 / RUNS, wallMs, maxWallMs };
}

beforeEach(() => {
  vi.useFakeTimers({ toFake: ["Date"] });
  setNow(T0);
  vi.spyOn(console, "log").mockImplementation(() => undefined);
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.useRealTimers();
});

describe("CPU per invocation (limits.cpu_ms)", () => {
  it("each kind of request and the alarm stay far below the configured limit", async () => {
    const h = await hostHarness();
    const worker = workerHarness(hostNamespace(h), UNLIMITED);
    const ok = (response: Response, ...statuses: number[]): void => {
      if (!statuses.includes(response.status)) throw new Error(`unexpected ${response.status}`);
    };
    // Wake the engine and start a show that keeps running while time stands still. The first request of
    // this process also compiles the code it runs (V8 compiles each function on its first call).
    const coldStart = performance.now();
    ok(await worker.fetch("POST", "/api/v1/shows"), 503);
    const coldWallMs = performance.now() - coldStart;
    await h.advanceTo(T0 + 4 * SECOND);
    const created = await worker.fetch("POST", "/api/v1/shows");
    ok(created, 201);
    const { showId } = (await created.json()) as { showId: string };
    const show = `/api/v1/shows/${showId}`;

    const results: Record<string, Cost> = {};
    results["GET /status"] = await measure(async () => ok(await worker.fetch("GET", "/api/v1/status"), 200));
    results["GET /status, a new isolate's first (salt fetch)"] = await measure(async () => {
      forgetDaySalt();
      ok(await worker.fetch("GET", "/api/v1/status"), 200);
    });
    results["GET /engine/stats from the copy"] = await measure(async () =>
      ok(await worker.fetch("GET", "/api/v1/engine/stats"), 200));
    results["GET /engine/stats with a report read"] = await measure(async () => {
      h.storage.sql.rows("DELETE FROM host_state WHERE key = 'stats'");
      ok(await worker.fetch("GET", "/api/v1/engine/stats"), 200);
    });
    results["GET state (to the engine)"] = await measure(async () =>
      ok(await worker.fetch("GET", `${show}/state?since=0`), 200));
    results["POST holds (to the engine, with a body)"] = await measure(async () =>
      ok(await worker.fetch("POST", `${show}/holds`, { body: JSON.stringify({ seats: ["A1", "A2"] }) }), 200));
    results["POST refused by Origin"] = await measure(async () =>
      ok(await worker.fetch("POST", "/api/v1/shows", { origin: "https://elsewhere.example" }), 403));
    results["alarm (engine report, decision, next alarm)"] = await measure(async () => {
      await h.host.alarm();
      if (!h.container.running) throw new Error("the engine stopped");
    });
    results["Durable Object start (migrate, watch)"] = await measure(() => h.restart());
    results["POST /shows (a new show, counted)"] = await measure(async (i) =>
      ok(await worker.fetch("POST", "/api/v1/shows", { ip: `198.51.${(i >> 8) & 255}.${i & 255}` }), 201));

    const lines = Object.entries(results).map(([name, result]) => `${name}: ${result.cpuMs.toFixed(3)} ms CPU, `
      + `${result.wallMs.toFixed(3)} ms wall per run (means of ${RUNS}); slowest run ${result.maxWallMs.toFixed(1)} ms wall`);
    console.info(`CPU per invocation, Node ${process.version} (${process.platform}, ${process.arch}); the first request `
      + `(waking, code not yet compiled): ${coldWallMs.toFixed(1)} ms wall\n${lines.join("\n")}`);

    const dearest = Math.max(...Object.values(results).map((result) => Math.max(result.cpuMs, result.wallMs)));
    for (const file of ["wrangler.live.jsonc", "wrangler.dev.jsonc"]) {
      const limit = configuredCpuMs(file);
      expect(limit, `${file} limits.cpu_ms`).not.toBeNull();
      expect(limit, `${file} limits.cpu_ms`).toBeGreaterThanOrEqual(LIMIT_MARGIN * dearest);
    }
    expect(configuredCpuMs("wrangler.dev.jsonc")).toBe(configuredCpuMs("wrangler.live.jsonc"));
    // Its own time limit (added in M6's review): with another program busy on the development machine, its 11,000
    // runs, warm-ups included, took longer than Vitest's default of 5 s, and the test failed with nothing wrong in
    // what it measures (TASKS.md, "Found in M6").
  }, 30_000);
});
