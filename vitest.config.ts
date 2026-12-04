// The Worker's tests (ARCHITECTURE.md Section 12, "Worker"): Vitest in Node, on the Worker's own modules
// and the real EngineHost class. `cloudflare:workers` exists only in the Workers runtime, so it is mapped
// to a stand-in base class; the Durable Object's SQLite is Node's own (node:sqlite), so the SQL that runs
// in production runs in the tests; the container, the namespace and the rate limiters are fakes.

import { fileURLToPath } from "node:url";
import { defineConfig } from "vitest/config";

export default defineConfig({
  resolve: {
    alias: {
      "cloudflare:workers": fileURLToPath(new URL("./worker/test/support/cloudflare-workers.ts", import.meta.url)),
    },
  },
  test: {
    include: ["worker/test/**/*.test.ts"],
    environment: "node",
  },
});
