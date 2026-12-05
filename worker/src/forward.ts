// What crosses from the visitor to the engine, and back (D38, Section 11, Requests). The forwarded request
// is built from nothing: the method, the path with the route's own query parameters, the body the Worker
// read, and an allowlist of headers, plus the `X-Visitor` hash the Worker sets. Nothing else crosses: no
// IP address, `X-Forwarded-For`, location or `cf` data reaches the Durable Object or the engine, and a
// visitor's own `X-Visitor` or `X-Engine-Api` is dropped. The Durable Object builds the engine's request
// the same way and adds `X-Engine-Api`.

import { API_RESPONSE_HEADERS } from "./problems";

/** Request headers that cross, besides `X-Visitor` (Section 11). */
export const REQUEST_HEADERS = ["authorization", "idempotency-key", "content-type"] as const;

/** Response headers that come back from the engine (Section 5: `Retry-After`, `Idempotency-Replayed`). */
export const RESPONSE_HEADERS = ["content-type", "retry-after", "idempotency-replayed"] as const;

export const VISITOR_HEADER = "x-visitor";

export const ENGINE_API_HEADER = "x-engine-api";

export const IDEMPOTENCY_KEY_HEADER = "idempotency-key";

/** The internal origin of forwarded requests; the Durable Object and the engine read the path only. */
export const INTERNAL_ORIGIN = "http://engine";

/** A request with only the allowlisted headers (and the extra ones given), and no `cf` data. */
export function allowlistedRequest(pathAndQuery: string, method: string, from: Headers,
  body: ArrayBuffer | null, extra: Readonly<Record<string, string>>): Request {
  const headers = new Headers();
  for (const name of REQUEST_HEADERS) {
    const value = from.get(name);
    if (value !== null) headers.set(name, value);
  }
  for (const [name, value] of Object.entries(extra)) headers.set(name, value);
  return new Request(`${INTERNAL_ORIGIN}${pathAndQuery}`, {
    method,
    headers,
    body: method === "GET" || method === "HEAD" ? null : body,
  });
}

/** The answer as the visitor gets it: its status and body, the allowlisted headers, the API headers. */
export function apiResponse(status: number, from: Headers, body: BodyInit | null): Response {
  const headers = new Headers(API_RESPONSE_HEADERS);
  for (const name of RESPONSE_HEADERS) {
    const value = from.get(name);
    if (value !== null) headers.set(name, value);
  }
  return new Response(body, { status, headers });
}
