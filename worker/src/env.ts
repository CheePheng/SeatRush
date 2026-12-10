// The bindings of the Worker and of its Durable Object (wrangler.live.jsonc, wrangler.dev.jsonc).

import type { EngineHost } from "./engine-host";

export interface Env {
  /** The one Durable Object, reached only through `engineStub` (D2). */
  ENGINE: DurableObjectNamespace<EngineHost>;
  /** The static game (Workers static assets). */
  ASSETS: Fetcher;
  /** Section 10: all /api/v1 requests, 240 per 60 s per visitor. */
  API_PER_VISITOR: RateLimit;
  /** Section 10: `POST /wake` and `POST /shows`, 5 per 60 s per visitor. */
  STARTS_PER_VISITOR: RateLimit;
  /** Section 10: `POST /wake` and `POST /shows`, 60 per 60 s for everyone together. */
  STARTS_GLOBAL: RateLimit;
  /** Dev only (wrangler.dev.jsonc): the engine's API, when no container is configured. */
  ENGINE_URL?: string;
  /** Dev only: the engine's management port. */
  ENGINE_MGMT_URL?: string;
  /** Production only (wrangler.live.jsonc `vars`): the trace whose `colo` line says where the Durable Object runs (Section 14). */
  COLO_TRACE_URL?: string;
}
