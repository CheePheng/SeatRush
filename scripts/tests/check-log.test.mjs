// Tests for scripts/check-log.mjs: node --test "scripts/tests/*.test.mjs". Each case writes a
// small log and a secrets file to a temporary folder and runs the checker on them, as a person
// would. Set CHECK_LOG_SCRIPT to the path of another copy of the checker to run the same cases
// against it.

import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const script = process.env.CHECK_LOG_SCRIPT ?? fileURLToPath(new URL("../check-log.mjs", import.meta.url));
const secrets = {
  visitor: "visitorhash1234",
  buyerToken: "0f0e0d0c-0000-4000-8000-000000000001.bWFjbWFjbWFj",
  keys: ["key-one", "key-two"],
};
const prefix = "2026-12-04T09:13:47.123+08:00  INFO 1 --- [engine] [show-1] d.s.e.show.LiveShow : ";

function check(lines, ...options) {
  const dir = mkdtempSync(join(tmpdir(), "check-log-"));
  try {
    const log = join(dir, "engine.log");
    const secretsFile = join(dir, "secrets.json");
    writeFileSync(log, `${lines.join("\n")}\n`);
    writeFileSync(secretsFile, JSON.stringify(secrets));
    const run = spawnSync(process.execPath, [script, log, secretsFile, ...options], { encoding: "utf8" });
    return { code: run.status, out: run.stdout + run.stderr };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

// Every form an IPv6 address can be written in. Until M5's review the checker knew only the full
// form and ::1, so most of these passed unseen.
const ipv6 = [
  "a compressed address 2001:db8::5 here",
  "link-local fe80::1 there",
  "with a zone fe80::1%eth0",
  "in brackets with a port [2001:db8:0:1::7]:443",
  "loopback ::1",
  "loopback in brackets [::1]:5432",
  "IPv4-mapped, in hex ::ffff:c000:280",
  "IPv4-mapped ::ffff:192.0.2.1",
  "full, as Java writes it, 0:0:0:0:0:0:0:1",
  "at the end of a sentence 2001:db8::5.",
  "before a colon fe80::1: refused",
];
for (const text of ipv6) {
  test(`finds the IPv6 address in "${text}"`, () => {
    const { code, out } = check([prefix + text]);
    assert.equal(code, 1, out);
    assert.ok(out.includes(`check-log: FOUND an IP address: ${prefix}${text}`), out);
    assert.ok(out.includes("check-log: 1 found"), out);
  });
}

test("finds an IPv4 address", () => {
  const { code, out } = check([`${prefix}from 192.0.2.7`]);
  assert.equal(code, 1, out);
  assert.ok(out.includes("check-log: 1 found"), out);
});

// What looks like an address and is not: times, a show's id before a colon, a method reference, a
// MAC address, a Java version, and Spring's banner, whose "::" is the unspecified address.
const notAddresses = [
  `${prefix}Started EngineApplication in 2.3 seconds (process running for 6.8)`,
  `${prefix}Show 6f1c2a3b-0d4e-4f5a-8b6c-7d8e9f0a1b2c: ending (visitor_left) at 12:34:56`,
  `${prefix}a method reference Foo::bar`,
  `${prefix}a MAC address 00:1a:2b:3c:4d:5e`,
  `${prefix}on Java 25.0.5.1`,
  `${prefix}a ratio 3:2`,
  " :: Spring Boot ::                (v4.2.0)",
];
for (const line of notAddresses) {
  test(`finds nothing in "${line.startsWith(prefix) ? line.slice(prefix.length) : line.trim()}"`, () => {
    const { code, out } = check([line]);
    assert.equal(code, 0, out);
    assert.ok(out.includes("check-log: nothing found"), out);
  });
}

test("reports the first API request's address apart, as designed", () => {
  const { code, out } = check([
    `${prefix}The first API request since the engine started came from 0:0:0:0:0:0:0:1`,
  ]);
  assert.equal(code, 0, out);
  assert.ok(out.includes("check-log: designed, once per start (Section 9): an IP address"), out);
  assert.ok(out.includes("check-log: nothing found"), out);
});

test("finds the visitor hash, the token, its mac and each key", () => {
  const { code, out } = check([
    `${prefix}visitor visitorhash1234`,
    `${prefix}token 0f0e0d0c-0000-4000-8000-000000000001.bWFjbWFjbWFj`,
    `${prefix}mac bWFjbWFjbWFj`,
    `${prefix}key key-two`,
  ]);
  assert.equal(code, 1, out);
  for (const what of ["the visitor hash", "the buyer token", "the token's mac", "idempotency key 2"]) {
    assert.ok(out.includes(`check-log: FOUND ${what}: `), `${what}\n${out}`);
  }
  // The token's line holds its mac too.
  assert.ok(out.includes("check-log: 5 found"), out);
});

test("finds lines that look like one per request", () => {
  const { code, out } = check([`${prefix}GET /actuator/health`, `${prefix}path /api/v1/shows`]);
  assert.equal(code, 1, out);
  assert.ok(out.includes("check-log: 2 found"), out);
});

test("--from starts the search at the first line with the text", () => {
  const { code, out } = check([`${prefix}before 192.0.2.7`, `${prefix}The show starts`, `${prefix}after`], "--from", "The show starts");
  assert.equal(code, 0, out);
  assert.ok(out.includes("lines searched from the first with The show starts"), out);
  assert.ok(out.includes("check-log: nothing found"), out);
});
