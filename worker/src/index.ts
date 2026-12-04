// The Seat Rush Worker (ARCHITECTURE.md Sections 3, 4 and 11). Static assets answer every path but /api/*
// (`run_worker_first`), with the headers of `_headers`, and run no Worker code. For /api/*, the Worker
// checks the route, the method, `Origin` (POST), the body's size and type, and the rate limits, and
// answers every refusal itself; the first four come before any Durable Object call. What passes is
// rebuilt from an allowlist of headers, with the visitor's salted hash as `X-Visitor`, and forwarded to
// the one Durable Object. It logs nothing per request, and never an address or a hash.

import { engineStub } from "./engine-stub";
import type { Env } from "./env";
import { allowlistedRequest, apiResponse, VISITOR_HEADER } from "./forward";
import { forbiddenOrigin, internalError, invalidRequest, methodNotAllowed, notFound, rateLimited } from "./problems";
import { forwardedPath, matchRoute, type Route } from "./routes";
import { daySaltKey } from "./salt";
import { MAX_BODY_BYTES } from "./settings";
import { ipKey, visitorHash } from "./visitor";

export { EngineHost } from "./engine-host";

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    if (url.pathname === "/api" || url.pathname.startsWith("/api/")) return handleApi(request, url, env);
    // Only /api/* is routed to this code (`run_worker_first`); anything else is a static asset.
    return env.ASSETS.fetch(request);
  },
} satisfies ExportedHandler<Env>;

export async function handleApi(request: Request, url: URL, env: Env): Promise<Response> {
  const match = matchRoute(request.method, url.pathname);
  if (match.kind === "not_found") return notFound();
  if (match.kind === "method_not_allowed") return methodNotAllowed(match.allow);
  const route = match.route;

  let body: ArrayBuffer | null = null;
  if (route.method === "POST") {
    // D26: same origin only. A POST must carry this Worker's own origin.
    if (request.headers.get("Origin") !== url.origin) return forbiddenOrigin();
    const read = await readBody(request);
    if (read === null) return invalidRequest(`The body is over ${MAX_BODY_BYTES} bytes.`);
    if (read.byteLength > 0 && !isJson(request.headers.get("Content-Type"))) {
      return invalidRequest("Send the body as application/json.");
    }
    body = read;
  }

  try {
    const salt = await daySaltKey(env);
    const visitor = await visitorHash(salt, ipKey(request.headers.get("CF-Connecting-IP")));
    if (!(await withinLimits(env, route, visitor))) return rateLimited();
    const forwarded = allowlistedRequest(forwardedPath(route, url), route.method, request.headers, body,
      { [VISITOR_HEADER]: visitor });
    const answer = await engineStub(env).fetch(forwarded);
    return apiResponse(answer.status, answer.headers, answer.body);
  } catch (error) {
    const errorId = crypto.randomUUID();
    console.error(`worker: an API request failed: error ${errorId}: ${error instanceof Error ? error.message : String(error)}`);
    return internalError(errorId);
  }
}

/** The body, at most MAX_BODY_BYTES, by `Content-Length` and then by reading at most one byte more. */
async function readBody(request: Request): Promise<ArrayBuffer | null> {
  const declared = Number(request.headers.get("Content-Length") ?? "0");
  if (declared > MAX_BODY_BYTES) return null;
  if (request.body === null) return new ArrayBuffer(0);
  const reader = request.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > MAX_BODY_BYTES) {
      await reader.cancel();
      return null;
    }
    chunks.push(value);
  }
  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return bytes.buffer;
}

function isJson(contentType: string | null): boolean {
  return contentType !== null && /^application\/json\s*(;|$)/i.test(contentType.trim());
}

/**
 * Section 10's Rate Limiting bindings, keyed by the visitor hash: every API request, then for starts the
 * visitor's own limit, and only then the shared one, so one visitor's excess never uses up everyone's.
 * A binding that fails lets the request through: the Durable Object's exact limits still apply.
 */
async function withinLimits(env: Env, route: Route, visitor: string): Promise<boolean> {
  const checks: [RateLimit, string][] = [[env.API_PER_VISITOR, visitor]];
  if (route.starts) checks.push([env.STARTS_PER_VISITOR, visitor], [env.STARTS_GLOBAL, "all"]);
  for (const [limiter, key] of checks) {
    try {
      const outcome = await limiter.limit({ key });
      if (!outcome.success) return false;
    } catch (error) {
      console.error(`worker: a rate limit check failed, request let through: ${error instanceof Error ? error.message : String(error)}`);
    }
  }
  return true;
}
