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
// visitor's. Exit code 1 if anything else is found.

import { readFileSync } from "node:fs";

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
  const ipv6 = /\b(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}\b|\[::1\]|(?<![\w:])::1(?![\w:])/i;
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
    if (ipv4.test(unversioned) || ipv6.test(unversioned)) {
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
