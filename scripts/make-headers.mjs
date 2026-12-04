#!/usr/bin/env node
// Writes the static assets' `_headers` file from its one template, worker/headers.template (ARCHITECTURE.md
// Section 11, D27). The template's only variable is the CSP's frame-ancestors, which this script fills: in
// production exactly 'self' and the portfolio's origin, so the game can be framed by the portfolio and by
// nothing else; a dev build (--dev) adds the local frame harness's origin, http://localhost:5174.
//
//   node scripts/make-headers.mjs [--dev] [--out <file>]
//
// The default output is game/public/_headers, which the game's build copies into game/dist (from M10);
// the local Worker's stand-in page uses worker/dev-assets/_headers (npm run dev:worker). Both copies are
// generated, and gitignored.

import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");

export const TEMPLATE_PATH = resolve(root, "worker/headers.template");

/** The only origin besides 'self' that may frame the game in production (CLAUDE.md, D27). */
export const PORTFOLIO_ORIGIN = "https://portfolio.doctorwilddoctorwild.workers.dev";

/** The local cross-origin frame harness (M10), allowed in dev builds only. */
export const DEV_FRAME_ORIGIN = "http://localhost:5174";

const PLACEHOLDER = "{{FRAME_ANCESTORS}}";

export function frameAncestors({ dev = false } = {}) {
  return ["'self'", PORTFOLIO_ORIGIN, ...(dev ? [DEV_FRAME_ORIGIN] : [])].join(" ");
}

/** The `_headers` text from a template: its one placeholder filled, and nothing else changed. */
export function makeHeaders({ dev = false, template = readFileSync(TEMPLATE_PATH, "utf8") } = {}) {
  const count = template.split(PLACEHOLDER).length - 1;
  if (count !== 1) throw new Error(`the template must have ${PLACEHOLDER} exactly once, not ${count} times`);
  const rules = template.split("\n").filter((line) => !line.trimStart().startsWith("#")).join("\n");
  const directives = rules.match(/frame-ancestors/g) ?? [];
  if (directives.length !== 1) throw new Error("the template must have one frame-ancestors directive");
  return template.replace(PLACEHOLDER, frameAncestors({ dev }));
}

function main() {
  const args = process.argv.slice(2);
  const dev = args.includes("--dev");
  const outIndex = args.indexOf("--out");
  const out = resolve(root, outIndex >= 0 ? args[outIndex + 1] : "game/public/_headers");
  mkdirSync(dirname(out), { recursive: true });
  writeFileSync(out, makeHeaders({ dev }));
  console.log(`make-headers: wrote ${out} (${dev ? "dev" : "production"}: frame-ancestors ${frameAncestors({ dev })})`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) main();
