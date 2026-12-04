// The routing table: the only paths the Worker forwards (ARCHITECTURE.md Section 5, Endpoints; Section
// 11, Requests). Anything else under /api is answered in the Worker (404, or 405 for a method the path
// does not take) and never reaches the Durable Object. `/api/v1/test/**`, the engine's load-test
// routes, is deliberately absent: the Worker never routes it.

/** Who answers a route: the Durable Object from its own state, or the engine behind it. */
export type AnsweredBy = "host" | "engine";

export interface Route {
  readonly name: RouteName;
  readonly method: "GET" | "POST";
  readonly pattern: RegExp;
  readonly answeredBy: AnsweredBy;
  /** `POST /wake` and `POST /shows`: their own, tighter rate limits (Section 10). */
  readonly starts: boolean;
  /** Query parameters the route takes; every other one is dropped before forwarding. */
  readonly query: readonly string[];
}

export type RouteName =
  | "status" | "wake" | "stats" | "createShow" | "state" | "skip" | "turnExtend" | "hold" | "holdExtend"
  | "release" | "pay" | "payment" | "away" | "leave";

/** Ids in paths are canonical UUIDs, as the engine writes them (Section 5, "As built in M5"). */
const ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
const SHOW = `/api/v1/shows/${ID}`;

function route(name: RouteName, method: Route["method"], path: string, answeredBy: AnsweredBy,
  options: { starts?: boolean; query?: string[] } = {}): Route {
  return { name, method, pattern: new RegExp(`^${path}$`), answeredBy, starts: options.starts ?? false,
    query: options.query ?? [] };
}

export const ROUTES: readonly Route[] = [
  route("status", "GET", "/api/v1/status", "host"),
  route("wake", "POST", "/api/v1/wake", "host", { starts: true }),
  route("stats", "GET", "/api/v1/engine/stats", "host"),
  route("createShow", "POST", "/api/v1/shows", "engine", { starts: true }),
  route("state", "GET", `${SHOW}/state`, "engine", { query: ["since"] }),
  route("skip", "POST", `${SHOW}/skip`, "engine"),
  route("turnExtend", "POST", `${SHOW}/turn/extend`, "engine"),
  route("hold", "POST", `${SHOW}/holds`, "engine"),
  route("holdExtend", "POST", `${SHOW}/holds/${ID}/extend`, "engine"),
  route("release", "POST", `${SHOW}/holds/${ID}/release`, "engine"),
  route("pay", "POST", `${SHOW}/payments`, "engine"),
  route("payment", "GET", `${SHOW}/payments/${ID}`, "engine"),
  route("away", "POST", `${SHOW}/away`, "engine"),
  route("leave", "POST", `${SHOW}/leave`, "engine"),
];

export type Match =
  | { readonly kind: "route"; readonly route: Route }
  | { readonly kind: "not_found" }
  | { readonly kind: "method_not_allowed"; readonly allow: readonly string[] };

/** The route for a method and path, or why there is none. */
export function matchRoute(method: string, pathname: string): Match {
  const routes = ROUTES.filter((candidate) => candidate.pattern.test(pathname));
  if (routes.length === 0) return { kind: "not_found" };
  const found = routes.find((candidate) => candidate.method === method);
  if (!found) return { kind: "method_not_allowed", allow: routes.map((candidate) => candidate.method) };
  return { kind: "route", route: found };
}

/** The path and the route's own query parameters, nothing else, for the forwarded request. */
export function forwardedPath(route: Route, url: URL): string {
  const query = new URLSearchParams();
  for (const name of route.query) {
    const value = url.searchParams.get(name);
    if (value !== null) query.set(name, value);
  }
  const search = query.toString();
  return search ? `${url.pathname}?${search}` : url.pathname;
}
