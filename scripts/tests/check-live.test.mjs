// Tests for the decisions in scripts/check-live.mjs: node --test "scripts/tests/*.test.mjs". The live requests
// themselves run only against the deployed app (the deploy workflow).

import { test } from "node:test";
import assert from "node:assert/strict";
import { foreignOriginCheck, frameAncestorsCheck, statusCheck } from "../check-live.mjs";
import { makeHeaders } from "../make-headers.mjs";

const csp = (headers) => headers.split("\n").find((line) => line.trim().startsWith("Content-Security-Policy:"))
  .split("Content-Security-Policy:")[1].trim();

test("frame-ancestors: the production headers pass, the development ones and a missing policy fail", () => {
  assert.equal(frameAncestorsCheck(csp(makeHeaders())).ok, true);
  assert.equal(frameAncestorsCheck(csp(makeHeaders({ dev: true }))).ok, false);
  assert.equal(frameAncestorsCheck("default-src 'self'; frame-ancestors 'self'").ok, false);
  assert.equal(frameAncestorsCheck("default-src 'self'").ok, false);
  assert.equal(frameAncestorsCheck(null).ok, false);
});

test("status: only a 200 with the engine asleep passes", () => {
  assert.equal(statusCheck(200, { engine: "asleep" }).ok, true);
  for (const engine of ["waking", "ready", "restarting"]) assert.equal(statusCheck(200, { engine }).ok, false);
  assert.equal(statusCheck(500, { engine: "asleep" }).ok, false);
  assert.equal(statusCheck(200, null).ok, false);
});

test("foreign Origin: only 403 forbidden_origin passes", () => {
  assert.equal(foreignOriginCheck(403, { code: "forbidden_origin" }).ok, true);
  assert.equal(foreignOriginCheck(404, { code: "show_not_found" }).ok, false);
  assert.equal(foreignOriginCheck(403, { code: "rate_limited" }).ok, false);
  assert.equal(foreignOriginCheck(403, null).ok, false);
});
