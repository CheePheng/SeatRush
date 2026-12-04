#!/usr/bin/env node
// Plays one visitor's whole show of Seat Rush against a base URL, as the game would (ARCHITECTURE.md
// Section 4, "A show"), and prints what happened: the queue, a skip, the suggested seat, the staged
// payment timeout and the retry with the same key, the ticket, and the end-of-show result.
//
//   node scripts/play.mjs <base URL> [options]
//   node scripts/play.mjs http://localhost:8080
//
// Options:
//   --no-skip           wait in the queue instead of skipping the wait
//   --report <URL>      the engine's management base URL (http://localhost:8081): print the engine
//                       report before the show, once it runs, and after it has ended
//   --example <file>    save the state polled just after the staged 202 there, pretty-printed (the
//                       shared/state.example.json of Section 12)
//   --secrets <file>    write the X-Visitor it sent, the buyer token and the idempotency keys used
//                       there, so a log can be searched for them (keep the file out of git: .tools/
//                       is ignored). Through the Worker its X-Visitor is dropped, so the file's
//                       "visitor" is not the hash the system used: put the Durable Object's (its
//                       visitor_shows table) in its place before searching (M6's review)
//
// It talks to the engine directly as the Durable Object does, so it sends X-Engine-Api: 1 and its
// own X-Visitor (a random, hash-like value); through the Worker (M6) those headers are dropped by
// its allowlist and set there. POSTs carry the base URL's own Origin, as the game's would.
// The exit code is 1 if the show did not end with a ticket, chargeCount 1, recoveredFromTimeout
// true, settledBy "retry" and a result with secondTicketsRefused 0, chargedTwice 0 and
// checkComplete true; so also if the show ended before the visitor paid (a sell-out while waiting
// with --no-skip), which until M5's second review passed with no ticket.

import { randomBytes, randomUUID } from "node:crypto";
import { writeFileSync } from "node:fs";

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const args = process.argv.slice(2);
const base = args.find((arg) => !arg.startsWith("--") && !isOptionValue(arg));
if (!base) {
  console.error("Usage: node scripts/play.mjs <base URL> [--no-skip] [--report <URL>] [--example <file>] [--secrets <file>]");
  process.exitCode = 2;
} else {
  await play(new URL(base)).catch((error) => {
    console.error(`play: stopped: ${error.message}`);
    process.exitCode = 1;
  });
}

function option(name) {
  const index = args.indexOf(name);
  return index >= 0 ? args[index + 1] : undefined;
}

function isOptionValue(arg) {
  const index = args.indexOf(arg);
  return index > 0 && ["--report", "--example", "--secrets"].includes(args[index - 1]);
}

function log(line) {
  console.log(`play: ${line}`);
}

/** JSON with two-space indents, arrays of plain values (the stream's [showTimeMs, ...]) on one line. */
export function pretty(value) {
  return `${JSON.stringify(value, null, 2).replace(/\[\s+([^\[\]{}]*?)\s+\]/g,
    (_, inner) => `[${inner.split(/,\s+/).join(", ")}]`)}\n`;
}

async function play(baseUrl) {
  const skip = !args.includes("--no-skip");
  const reportUrl = option("--report");
  const examplePath = option("--example");
  const secretsPath = option("--secrets");
  const visitor = randomBytes(16).toString("hex");
  const keys = [];
  const api = (path) => new URL(`/api/v1${path}`, baseUrl);
  let token = null;

  async function call(method, path, body, key) {
    const headers = { "X-Engine-Api": "1", "X-Visitor": visitor };
    if (token) headers.Authorization = `Bearer ${token}`;
    if (method === "POST") {
      headers["Content-Type"] = "application/json";
      headers.Origin = baseUrl.origin;
      headers["Idempotency-Key"] = key;
      keys.push(key);
    }
    const started = performance.now();
    const response = await fetch(api(path), {
      method,
      headers,
      body: method === "POST" ? JSON.stringify(body ?? {}) : undefined,
      signal: AbortSignal.timeout(60_000),
    });
    const text = await response.text();
    let json = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      json = null;
    }
    return {
      status: response.status,
      json,
      text,
      ms: Math.round(performance.now() - started),
      replayed: response.headers.get("Idempotency-Replayed") === "true",
      retryAfter: Number(response.headers.get("Retry-After") ?? "0"),
    };
  }

  async function report(when) {
    if (!reportUrl) return;
    const response = await fetch(new URL("/actuator/engine", reportUrl), { signal: AbortSignal.timeout(10_000) });
    const body = await response.json();
    log(`engine report ${when}: runningShows ${body.runningShows}, idleForMs ${body.idleForMs}, ` +
      `showRanSinceStart ${body.showRanSinceStart}, shows ${body.shows.length}, stats ${JSON.stringify(body.stats)}`);
  }

  log(`base ${baseUrl.origin}, visitor ${visitor.slice(0, 8)}..., ${skip ? "skips the wait" : "waits in the queue"}`);
  await report("before the show");

  // Create the show; the same key again if the server is waking, full or restarting.
  const createKey = randomUUID();
  let created;
  for (let attempt = 1; ; attempt++) {
    created = await call("POST", "/shows", {}, createKey);
    if (created.status !== 503 || attempt >= 30) break;
    log(`POST /shows -> 503 ${created.json?.code}; again in ${created.retryAfter || 1} s`);
    await sleep(1_000 * (created.retryAfter || 1));
  }
  if (created.status !== 201) throw new Error(`POST /shows answered ${created.status} ${created.text}`);
  const showId = created.json.showId;
  token = created.json.buyerToken;
  log(`POST /shows -> 201 in ${created.ms} ms: show ${showId}, seed ${created.json.seed}, settings v${created.json.settingsVersion}, phase ${created.json.state.phase}`);
  await report("with the show running");

  const checks = [];
  const check = (what, ok) => checks.push({ what, ok });
  let cursor = created.json.state.cursor;
  let state = created.json.state;
  let lastPhase = null;
  let skipped = false;
  let hold = null;
  let ticket = null;
  let polls = 0;
  const seen = { changes: 0, admitted: 0 };

  const deadline = Date.now() + 20 * 60_000;
  while (Date.now() < deadline) {
    const polled = await call("GET", `/shows/${showId}/state?since=${cursor}`);
    polls++;
    if (polled.status === 404 || polled.status === 410) {
      throw new Error(`the state answered ${polled.status} ${polled.text}`);
    }
    if (polled.status !== 200) {
      log(`state -> ${polled.status} ${polled.json?.code}; polling on`);
      await sleep(1_000);
      continue;
    }
    state = polled.json;
    cursor = state.cursor;
    seen.changes += state.seats.changes.length;
    seen.admitted += state.queue.admitted.reduce((sum, [, count]) => sum + count, 0);
    const you = state.you;
    if (state.phase !== lastPhase) {
      lastPhase = state.phase;
      const queue = state.phase === "queue"
        ? `, place ${you.place}, ${you.ahead} ahead, estimate ${you.estimateMs} ms (${you.estimateBasis}), first estimate ${you.firstEstimateMs} ms`
        : "";
      log(`phase ${state.phase} at ${state.showTimeMs} ms of show time (speed ${state.speed})${queue}; seats free ${state.seats.free}, held ${state.seats.held}, sold ${state.seats.sold}`);
    }
    if (state.result) break;

    if (state.phase === "queue" && skip && !skipped) {
      skipped = true;
      const answer = await call("POST", `/shows/${showId}/skip`, {}, randomUUID());
      log(`skip -> ${answer.status} ${answer.text}`);
    } else if (state.phase === "turn" && !hold) {
      const seatId = you.suggestedSeatId;
      const answer = await call("POST", `/shows/${showId}/holds`, { seatId, fallback: "next_best" }, randomUUID());
      log(`hold the suggested seat ${seatId} (next_best) -> ${answer.status} in ${answer.ms} ms: ${answer.text}`);
      if (answer.status !== 201) throw new Error("no seat held");
      hold = answer.json;
      await pay(hold);
      continue;
    }
    await sleep(state.nextPollMs ?? 1_000);
  }

  async function pay(held) {
    const payKey = randomUUID();
    const body = { holdId: held.holdId, amountCoins: 48 };
    const first = await call("POST", `/shows/${showId}/payments`, body, payKey);
    log(`pay -> ${first.status} after ${first.ms} ms: ${first.text}`);
    check("the first payment timed out, staged: 202 with staged true", first.status === 202 && first.json?.staged === true);
    if (examplePath) {
      const example = await call("GET", `/shows/${showId}/state?since=${cursor}`);
      if (example.status === 200) {
        writeFileSync(examplePath, pretty(example.json));
        log(`saved the state after the 202 (phase ${example.json.phase}) to ${examplePath}`);
      }
    }
    const retry = await call("POST", `/shows/${showId}/payments`, body, payKey);
    log(`try again with the same key -> ${retry.status} after ${retry.ms} ms: ${retry.text}`);
    if (retry.status === 201) {
      ticket = retry.json.ticket;
      log(`ticket ${ticket.ticketId}: row ${ticket.row} seat ${ticket.number}, ${ticket.block}; chargeCount ${retry.json.chargeCount}, ` +
        `recoveredFromTimeout ${retry.json.recoveredFromTimeout}, settledBy ${retry.json.settledBy}, retryFoundCharge ${retry.json.retryFoundCharge}`);
    }
    check("the retry answered 201 with the ticket", retry.status === 201 && Boolean(retry.json?.ticket));
    check("chargeCount 1", retry.json?.chargeCount === 1);
    check("recoveredFromTimeout true", retry.json?.recoveredFromTimeout === true);
    check('settledBy "retry"', retry.json?.settledBy === "retry");
  }

  const result = state.result;
  log(`${polls} polls; ${seen.changes} seat changes and ${seen.admitted} admissions seen in the stream`);
  if (!result) throw new Error("the show did not end in time");
  log(`result ${JSON.stringify(result)}`);
  check("a ticket was bought", Boolean(ticket?.ticketId));
  check("the state's ticket is the one bought", Boolean(ticket?.ticketId) && state.you.ticket?.ticketId === ticket.ticketId);
  check("secondTicketsRefused 0", result.secondTicketsRefused === 0);
  check("chargedTwice 0", result.chargedTwice === 0);
  check("checkComplete true", result.checkComplete === true);
  await sleep(2_000);
  await report("after the show ended (2 s later)");

  if (secretsPath) {
    writeFileSync(secretsPath, `${JSON.stringify({ visitor, buyerToken: token, keys }, null, 2)}\n`);
    log(`wrote its X-Visitor (the visitor hash only when it talks to the engine directly), the buyer token and ` +
      `${keys.length} keys to ${secretsPath}`);
  }
  for (const { what, ok } of checks) log(`${ok ? "ok    " : "FAILED"} ${what}`);
  if (checks.some(({ ok }) => !ok)) process.exitCode = 1;
}
