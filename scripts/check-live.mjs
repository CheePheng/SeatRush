#!/usr/bin/env node
// The checks of the live app after every deploy (M9; ARCHITECTURE.md Sections 5 and 11), none of which wakes
// the engine:
//   - the page's Content-Security-Policy lets exactly this page and the portfolio frame it (frame-ancestors);
//   - GET /api/v1/status says the engine is asleep;
//   - a POST with a foreign Origin gets 403 forbidden_origin. It goes to a show route, which never wakes the
//     engine, so even a Worker that let it through would not start the container.
// It prints a line per check and what /status says about the day (hostColo among it), and exits 1 if a check
// fails. The deploy workflow runs it; it runs from anywhere:
//
//   node scripts/check-live.mjs https://seat-rush.doctorwilddoctorwild.workers.dev

import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { PORTFOLIO_ORIGIN } from "./make-headers.mjs";

/** A show id no show has: the foreign-Origin POST goes to its `leave` route. */
const NO_SHOW = "00000000-0000-4000-8000-000000000000";

/** The CSP's frame-ancestors must be exactly 'self' and the portfolio (no development origin in production). */
export function frameAncestorsCheck(csp) {
  if (!csp) return { ok: false, detail: "no Content-Security-Policy" };
  const directive = csp.split(";").map((part) => part.trim()).find((part) => part.startsWith("frame-ancestors "));
  if (!directive) return { ok: false, detail: "no frame-ancestors directive" };
  const sources = directive.split(/\s+/).slice(1);
  const expected = ["'self'", PORTFOLIO_ORIGIN];
  const ok = sources.length === expected.length && expected.every((source) => sources.includes(source));
  return { ok, detail: directive };
}

/** GET /api/v1/status must answer 200 with the engine asleep. */
export function statusCheck(status, body) {
  const engine = body?.engine;
  return { ok: status === 200 && engine === "asleep", detail: `${status}, engine ${engine ?? "(none)"}` };
}

/** A POST with a foreign Origin must get 403 forbidden_origin. */
export function foreignOriginCheck(status, body) {
  return { ok: status === 403 && body?.code === "forbidden_origin", detail: `${status} ${body?.code ?? "(no code)"}` };
}

async function readJson(response) {
  const text = await response.text();
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

async function main(base) {
  const origin = new URL(base).origin;
  const timeout = () => AbortSignal.timeout(20_000);
  const page = await fetch(`${origin}/`, { signal: timeout() });
  await page.arrayBuffer();
  const checks = [["page", { ok: page.status === 200, detail: `GET / ${page.status}` }],
    ["frame-ancestors", frameAncestorsCheck(page.headers.get("content-security-policy"))]];
  const statusAnswer = await fetch(`${origin}/api/v1/status`, { signal: timeout() });
  const status = await readJson(statusAnswer);
  checks.push(["status", statusCheck(statusAnswer.status, status)]);
  const foreign = await fetch(`${origin}/api/v1/shows/${NO_SHOW}/leave`, {
    method: "POST",
    headers: { Origin: "https://foreign.example", "Content-Type": "application/json" },
    body: "{}",
    signal: timeout(),
  });
  checks.push(["foreign Origin", foreignOriginCheck(foreign.status, await readJson(foreign))]);
  for (const [name, { ok, detail }] of checks) console.log(`check-live: ${ok ? "ok    " : "FAILED"} ${name}: ${detail}`);
  if (status) {
    console.log(`check-live: status: hostColo ${status.hostColo}, box office ${status.boxOffice}, used today ` +
      `${status.budget?.usedTodayMs} ms of ${status.budget?.stopsAtMs}, wakes measured ${status.wakesMeasured}, ` +
      `typical wake ${status.typicalWakeMs} ms, latest wake ${status.latestWakeMs} ms`);
  }
  if (checks.some(([, check]) => !check.ok)) process.exitCode = 1;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const base = process.argv[2];
  if (!base) {
    console.error("Usage: node scripts/check-live.mjs <base URL>");
    process.exitCode = 2;
  } else {
    main(base).catch((error) => {
      console.error(`check-live: ${base}: ${error instanceof Error ? error.message : String(error)}`);
      process.exitCode = 1;
    });
  }
}
