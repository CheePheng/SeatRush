// The answers the Worker and the Durable Object give themselves: RFC 9457 problem details with a stable
// `code`, in the engine's shape and order (ARCHITECTURE.md Section 5, Errors; D30), and the headers
// every API response from the Worker carries (Section 11, Headers).

import { RETRY_SECONDS } from "./settings";

export const PROBLEM_JSON = "application/problem+json";

/** Section 11: added to every API response the Worker sends, whoever made it. */
export const API_RESPONSE_HEADERS: Readonly<Record<string, string>> = {
  "Cache-Control": "no-store",
  "X-Content-Type-Options": "nosniff",
  "Cross-Origin-Resource-Policy": "same-origin",
};

type Extra = Record<string, unknown>;

/** A problem with a `code`; `429` and `503` also carry `Retry-After` and `retryAfterSeconds`. */
export function problem(status: number, code: string, title: string, detail: string, extra: Extra = {},
  retryAfterSeconds?: number): Response {
  const body: Extra = { type: `/api/v1/problems/${code}`, title, status, detail, code, ...extra };
  if (retryAfterSeconds !== undefined) body.retryAfterSeconds = retryAfterSeconds;
  return json(status, body, PROBLEM_JSON, retryAfterSeconds);
}

/** A JSON answer with the API headers. */
export function json(status: number, body: unknown, contentType = "application/json",
  retryAfterSeconds?: number): Response {
  const headers = new Headers({ "Content-Type": contentType, ...API_RESPONSE_HEADERS });
  if (retryAfterSeconds !== undefined) headers.set("Retry-After", String(retryAfterSeconds));
  return new Response(JSON.stringify(body), { status, headers });
}

// The Worker's own refusals (Section 11, Requests). A path outside Section 5's table and a method a
// path does not take have no code, like the engine's own 404 for a path it does not have.

export const notFound = (): Response =>
  json(404, { type: "about:blank", title: "Not Found", status: 404 }, PROBLEM_JSON);

export function methodNotAllowed(allow: readonly string[]): Response {
  const response = json(405, { type: "about:blank", title: "Method Not Allowed", status: 405 }, PROBLEM_JSON);
  response.headers.set("Allow", allow.join(", "));
  return response;
}

export const invalidRequest = (detail: string): Response =>
  problem(400, "invalid_request", "Invalid request", detail);

export const forbiddenOrigin = (): Response =>
  problem(403, "forbidden_origin", "Forbidden origin", "This API answers requests from its own page only.");

export const rateLimited = (): Response =>
  problem(429, "rate_limited", "Too many requests", "Too many requests from your connection. Try again shortly.",
    {}, RETRY_SECONDS.rateLimited);

// The Durable Object's (Section 5's table, "Answered by: Durable Object").

export const showNotFound = (): Response =>
  problem(404, "show_not_found", "Show not found",
    "No such show: it never existed, or the server has restarted since.");

export const visitorHourlyLimit = (limit: number, retryAfterSeconds: number): Response =>
  problem(429, "visitor_hourly_limit", "Hourly limit reached",
    `That's ${limit} shows in the last hour, the most the server runs for one visitor.`, { limit },
    retryAfterSeconds);

export const visitorDailyLimit = (minutes: number, reopensAt: string, retryAfterSeconds: number): Response =>
  problem(429, "visitor_daily_limit", "Daily limit reached",
    `That's ${minutes} minutes of shows today, the most the server runs for one visitor.`,
    { minutes, reopensAt }, retryAfterSeconds);

export const engineAsleep = (): Response =>
  problem(503, "engine_asleep", "Engine asleep",
    "The server is asleep. Its numbers come back when someone plays.", {}, RETRY_SECONDS.asleep);

export const engineWaking = (): Response =>
  problem(503, "engine_waking", "Engine waking", "The server is waking up. Send the same request again shortly.",
    {}, RETRY_SECONDS.waking);

export const engineRestarting = (): Response =>
  problem(503, "engine_restarting", "Engine restarting",
    "The server is restarting. It will take new shows in a moment.", {}, RETRY_SECONDS.restarting);

export const closedForToday = (reopensAt: string, retryAfterSeconds: number): Response =>
  problem(503, "closed_for_today", "Closed for today",
    "The server has used its running time for today.", { reopensAt }, retryAfterSeconds);

export const internalError = (errorId: string): Response =>
  problem(500, "internal_error", "Internal error", "Something went wrong. Try again.", { errorId });
