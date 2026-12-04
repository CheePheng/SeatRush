// D2, D35: one Durable Object, named by one constant, with the location hint, made in one function.

import { readdirSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ENGINE_NAME, LOCATION_HINT, engineStub } from "../src/engine-stub";
import { FakeNamespace, T0, setNow, workerHarness } from "./support/fakes";

const SRC = fileURLToPath(new URL("../src/", import.meta.url));

describe("the engine stub", () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ["Date"] });
    setNow(T0);
  });
  afterEach(() => vi.useRealTimers());

  it("is made in one function, with the constant name and the location hint", () => {
    const namespace = new FakeNamespace();
    engineStub({ ENGINE: namespace as never });
    expect(ENGINE_NAME).toBe("engine");
    expect(LOCATION_HINT).toBe("apac");
    expect(namespace.idFromNameCalls).toEqual(["engine"]);
    expect(namespace.getCalls).toHaveLength(1);
    expect(namespace.getCalls[0]?.options).toEqual({ locationHint: "apac" });
    expect(namespace.getCalls[0]?.id).toEqual({ name: "engine" });
  });

  it("takes nothing from a request: its only parameter is the environment", () => {
    expect(engineStub.length).toBe(1);
  });

  it("is the only place in the Worker that names a Durable Object or calls the namespace", () => {
    const files = readdirSync(SRC).filter((name) => name.endsWith(".ts"));
    expect(files).toContain("engine-stub.ts");
    for (const file of files) {
      if (file === "engine-stub.ts") continue;
      const text = readFileSync(`${SRC}${file}`, "utf8");
      expect(text, file).not.toMatch(/idFromName|idFromString|newUniqueId|getByName|jurisdiction\(/);
      expect(text, file).not.toMatch(/\bENGINE\s*\./);
    }
    const stub = readFileSync(`${SRC}engine-stub.ts`, "utf8");
    expect(stub.match(/idFromName\(/g)).toHaveLength(1);
  });

  it("sends every request, whatever its path, headers or address, to the same object with the hint", async () => {
    const namespace = new FakeNamespace();
    const worker = workerHarness(namespace);
    await worker.fetch("GET", "/api/v1/status", { ip: "198.51.100.1", headers: { "X-Visitor": "evil-name-1" } });
    await worker.fetch("POST", "/api/v1/shows", { ip: "2001:db8::1", headers: { "Idempotency-Key": "k1" } });
    await worker.fetch("GET", "/api/v1/shows/00000000-0000-4000-8000-000000000001/state?since=4",
      { headers: { Authorization: "Bearer x", "X-Durable-Object": "other" } });
    await worker.fetch("POST", "/api/v1/wake", { body: JSON.stringify({ name: "other" }) });
    expect(namespace.fetched).toHaveLength(4);
    expect(new Set(namespace.idFromNameCalls)).toEqual(new Set(["engine"]));
    for (const call of namespace.getCalls) expect(call.options).toEqual({ locationHint: "apac" });
  });
});
