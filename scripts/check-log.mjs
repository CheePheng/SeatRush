#!/usr/bin/env node
// Searches an engine log for what must never be in it (ARCHITECTURE.md Section 11): the visitor's
// hash, the buyer token (and its mac), the idempotency keys, IP addresses, and lines that look like
// one per request (a method and an API path). Run it on the log of a show that scripts/play.mjs
// played with --secrets:
//
//   node scripts/check-log.mjs <engine log> <secrets file> [--from <text>]
//
// --from starts the search at the first line that contains the text (for example the show's id, or
// a line logged just before the show). The engine's once-per-start line with the first API request's
// address (Section 9) is reported apart: it is designed, and holds the platform's address, never a
// visitor's. Exit code 1 if anything else is found. scripts/tests/check-log.test.mjs tests it:
// node --test "scripts/tests/*.test.mjs" (Node takes a pattern there, not a folder).

import { readFileSync } from "node:fs";
import { isIPv6 } from "node:net";

const [logPath, secretsPath] = process.argv.slice(2).filter((arg, i, all) => !arg.startsWith("--") && all[i - 1] !== "--from");
const fromIndex = process.argv.indexOf("--from");
const from = fromIndex > 0 ? process.argv[fromIndex + 1] : undefined;

if (!logPath || !secretsPath) {
  console.error("Usage: node scripts/check-log.mjs <engine log> <secrets file> [--from <text>]");
  process.exitCode = 2;
} else {
  check();
}

function check() {
  let lines = readFileSync(logPath, "utf8").split(/\r?\n/);
  if (from) {
    const start = lines.findIndex((line) => line.includes(from));
    if (start < 0) {
      console.error(`check-log: no line contains ${from}`);
      process.exitCode = 2;
      return;
    }
    lines = lines.slice(start);
  }
  const secrets = JSON.parse(readFileSync(secretsPath, "utf8"));
  const mac = secrets.buyerToken.slice(secrets.buyerToken.indexOf(".") + 1);
  const needles = [
    ["the visitor hash", secrets.visitor],
    ["the buyer token", secrets.buyerToken],
    ["the token's mac", mac],
    ...secrets.keys.map((key, i) => [`idempotency key ${i + 1}`, key]),
  ];
  const ipv4 = /\b(?:\d{1,3}\.){3}\d{1,3}\b/;
  const perRequest = /\b(GET|POST|PUT|DELETE|OPTIONS)\s+\/|\/api\/v1\//;
  const firstRequest = "The first API request since the engine started came from";

  const logged = lines.filter((line) => /\s(TRACE|DEBUG|INFO|WARN|ERROR)\s/.test(line));
  const found = [];
  const designed = [];
  for (const line of lines) {
    for (const [what, value] of needles) {
      if (value && line.includes(value)) found.push(`${what}: ${line}`);
    }
    // A Java version (Java 25.0.5.1) is not an address.
    const unversioned = line.replace(/Java \d+(?:\.\d+)*/g, "Java");
    if (ipv4.test(unversioned) || hasIpv6(unversioned)) {
      (line.includes(firstRequest) ? designed : found).push(`an IP address: ${line}`);
    }
    if (perRequest.test(line)) found.push(`a line per request: ${line}`);
  }
  console.log(`check-log: ${lines.length} lines searched${from ? ` from the first with ${from}` : ""}, ${logged.length} of them log lines; ` +
    `${needles.length} values searched for (the visitor hash, the token, its mac and ${secrets.keys.length} keys)`);
  for (const line of designed) console.log(`check-log: designed, once per start (Section 9): ${line}`);
  for (const line of found) console.log(`check-log: FOUND ${line}`);
  console.log(`check-log: ${found.length === 0 ? "nothing found" : `${found.length} found`}`);
  if (found.length > 0) process.exitCode = 1;
}

// Whether the line holds an IPv6 address in any form it can be written in: full (Java's
// 0:0:0:0:0:0:0:1), compressed (2001:db8::5, fe80::1, ::1), in brackets with a port, with a zone
// (%eth0), or with an IPv4 address at the end (::ffff:192.0.2.1). Each run of hex digits, colons and
// dots that holds a colon and stands alone (not part of a longer word, so Foo::bar is not one) is
// checked by Node's own parser, also without a full stop or a single colon after it, as a sentence
// may end with one. Times (09:13:47.123) and MAC addresses are not addresses to it, and "::" alone
// (the unspecified address, as in Spring's banner, ":: Spring Boot ::") names nobody. (Changed after
// M5's review: a pattern matched only the full form and ::1, so 2001:db8::5 passed unseen.)
function hasIpv6(line) {
  for (const [run] of line.matchAll(/(?<![\w.:])[0-9a-f.:]*:[0-9a-f.:]*(?![\w:])/gi)) {
    if (!/[0-9a-f]/i.test(run)) continue;
    const trimmed = run.replace(/\.+$/, "");
    const unpunctuated = trimmed.endsWith(":") && !trimmed.endsWith("::") ? trimmed.slice(0, -1) : trimmed;
    if (isIPv6(run) || isIPv6(trimmed) || isIPv6(unpunctuated)) return true;
  }
  return false;
}
