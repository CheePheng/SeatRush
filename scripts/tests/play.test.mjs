// Tests for scripts/play.mjs: node --test "scripts/tests/*.test.mjs". Each case serves a stand-in
// engine from this process (the API's answers, no Java) and runs the script against it, as a person
// would, then reads its exit code. Set PLAY_SCRIPT to the path of another copy of the script to run
// the same cases against it. Added after M5's second review: a show that ended before the visitor
// paid (sold out while they waited with --no-skip) left the payment's checks out, and the script
// printed no ticket and exited 0.

import { test } from "node:test";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createServer } from "node:http";
import { fileURLToPath } from "node:url";

const script = process.env.PLAY_SCRIPT ?? fileURLToPath(new URL("../play.mjs", import.meta.url));
const showId = "00000000-0000-4000-8000-000000000001";
const result = {
  endReason: "sold_out", seats: 432, sold: 432, secondTicketsRefused: 0, seatLedgerMismatches: 0, chargedTwice: 0,
  chargesWithoutTicketOrRefund: 0, ticketsWithoutOneCharge: 0, outOfOrderAdmissions: 0, checkComplete: true,
};
const ticket = { ticketId: "AB1-C2", row: "C", number: 2, block: "Front centre" };

/** A state as GET /state answers it, with only what the script reads. */
function state(phase, { you = {}, withResult = false } = {}) {
  return {
    cursor: 1, showTimeMs: 50_000, speed: 1, phase, nextPollMs: 50,
    you: { place: 400, ahead: 10, estimateMs: 1_000, estimateBasis: "gate_rate", firstEstimateMs: 1_000, ticket: null, ...you },
    queue: { waiting: 0, admitted: [] },
    seats: { free: 0, held: 0, sold: 432, changes: [] },
    result: withResult ? result : null,
  };
}

/** Serves `answer(method, path, body)` ({ status, json }) on a free port of 127.0.0.1. */
async function engine(answer) {
  const server = createServer((request, response) => {
    let body = "";
    request.on("data", (chunk) => { body += chunk; });
    request.on("end", () => {
      const { status, json } = answer(request.method, request.url, body ? JSON.parse(body) : null, request.headers);
      response.writeHead(status, { "Content-Type": "application/json" });
      response.end(JSON.stringify(json));
    });
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  return { url: `http://127.0.0.1:${server.address().port}`, close: () => new Promise((resolve) => server.close(resolve)) };
}

/** Runs the script against the stand-in engine; its exit code and output. */
async function play(answer) {
  const stand = await engine(answer);
  try {
    const child = spawn(process.execPath, [script, stand.url, "--no-skip"], { stdio: ["ignore", "pipe", "pipe"] });
    let out = "";
    child.stdout.on("data", (chunk) => { out += chunk; });
    child.stderr.on("data", (chunk) => { out += chunk; });
    const code = await new Promise((resolve) => child.on("close", resolve));
    return { code, out };
  } finally {
    await stand.close();
  }
}

const created = { status: 201, json: { showId, buyerToken: "buyer.mac", seed: 1, settingsVersion: 1, state: state("queue") } };

test("a show that sells out before the visitor pays fails the run", async () => {
  const { code, out } = await play((method, path) => {
    if (method === "POST" && path === "/api/v1/shows") return created;
    if (method === "GET" && path.startsWith(`/api/v1/shows/${showId}/state`)) {
      return { status: 200, json: state("ended", { you: { outcome: "sold_out" }, withResult: true }) };
    }
    return { status: 404, json: {} };
  });
  assert.equal(code, 1, out);
  assert.ok(out.includes("play: FAILED a ticket was bought"), out);
  assert.ok(out.includes("play: FAILED the state's ticket is the one bought"), out);
});

test("a whole show with the staged timeout and the retry's ticket passes", async () => {
  const keys = new Set();
  let paid = false;
  const { code, out } = await play((method, path, body, headers) => {
    if (method === "POST" && path === "/api/v1/shows") return created;
    if (method === "GET" && path.startsWith(`/api/v1/shows/${showId}/state`)) {
      return paid
        ? { status: 200, json: state("ended", { you: { outcome: "ticket", ticket }, withResult: true }) }
        : { status: 200, json: state("turn", { you: { suggestedSeatId: 7 } }) };
    }
    if (method === "POST" && path === `/api/v1/shows/${showId}/holds` && body.seatId === 7) {
      return { status: 201, json: { holdId: "hold-1", seatId: 7, heldUntilMs: 170_000, extensionsLeft: 10, fellBack: false } };
    }
    if (method === "POST" && path === `/api/v1/shows/${showId}/payments` && body.holdId === "hold-1") {
      const key = headers["idempotency-key"];
      if (!keys.has(key)) {
        keys.add(key);
        return { status: 202, json: { paymentId: "payment-1", status: "unknown", staged: true } };
      }
      paid = true;
      return {
        status: 201,
        json: { paymentId: "payment-1", ticket, chargeCount: 1, recoveredFromTimeout: true, settledBy: "retry", retryFoundCharge: true },
      };
    }
    return { status: 404, json: {} };
  });
  assert.equal(code, 0, out);
  assert.ok(out.includes("play: ticket AB1-C2: row C seat 2, Front centre; chargeCount 1"), out);
  assert.ok(!out.includes("FAILED"), out);
});
