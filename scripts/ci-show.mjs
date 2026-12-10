#!/usr/bin/env node
// Writes game/src/ci-show.json: the whole show the engine's native image played in CI (the "Smoke-test
// show" notice of scripts/check-image.sh), with the run's link, commit and date. The game's "How it
// works" panel shows these numbers; they are taken from GitHub by this script, never typed in (D39).
//
//   node scripts/ci-show.mjs [--run <run id>] [--out <file>]
//
// Without --run it reads the latest successful run of ci.yml on main. It makes three calls to GitHub's
// public API (60 an hour without signing in; GITHUB_TOKEN is used if set). Exit code 1 if the run has
// no smoke-test result or the result is not a clean, complete show; 2 for a usage error. Tested by
// scripts/tests/ci-show.test.mjs.

import { writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const REPO = "CheePheng/SeatRush";
const API = `https://api.github.com/repos/${REPO}`;
const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const DEFAULT_OUT = resolve(root, "game/src/ci-show.json");

/** The numbers the panel shows, from the result line of play.mjs. */
const KEPT = [
  "endReason",
  "seats",
  "sold",
  "durationWallMs",
  "durationShowMs",
  "secondTicketsRefused",
  "seatLedgerMismatches",
  "chargedTwice",
  "chargesWithoutTicketOrRefund",
  "ticketsWithoutOneCharge",
  "paymentsRetried",
  "triedTakenSeats",
  "races",
  "outOfOrderAdmissions",
  "checkComplete",
];

/**
 * Reads the smoke-test notice's text: the seed from "POST /shows" and the "play: result {json}" line.
 * Throws if either is missing or the result lacks a kept field.
 */
export function parseSmokeShow(message) {
  const lines = message.split(/\r?\n/);
  const seedLine = lines.find((line) => line.includes("POST /shows"));
  const seed = seedLine?.match(/\bseed (\d+)/)?.[1];
  const resultLine = lines.find((line) => line.startsWith("play: result "));
  if (seed === undefined) throw new Error("no seed in the notice's POST /shows line");
  if (resultLine === undefined) throw new Error("no 'play: result' line in the notice");
  const result = JSON.parse(resultLine.slice("play: result ".length));
  const kept = { seed: Number(seed) };
  for (const key of KEPT) {
    if (!(key in result)) throw new Error(`the result has no ${key}`);
    kept[key] = result[key];
  }
  // The smoke test skips the wait, so part of its wall-clock time ran 8 times faster.
  kept.fastForwarded = result.yourWait?.skipped === true;
  return kept;
}

/** What makes a result fit to publish as the engine's proof: complete, and every money and seat check 0. */
export function problemsWith(show) {
  const problems = [];
  if (show.checkComplete !== true) problems.push("the end-of-show check didn't finish");
  for (const key of ["secondTicketsRefused", "seatLedgerMismatches", "chargedTwice", "chargesWithoutTicketOrRefund", "ticketsWithoutOneCharge"]) {
    if (show[key] !== 0) problems.push(`${key} is ${show[key]}`);
  }
  if (!(show.sold > 0 && show.sold <= show.seats)) problems.push(`sold ${show.sold} of ${show.seats}`);
  return problems;
}

async function github(path) {
  const headers = { "User-Agent": "seat-rush-ci-show", Accept: "application/vnd.github+json" };
  if (process.env.GITHUB_TOKEN) headers.Authorization = `Bearer ${process.env.GITHUB_TOKEN}`;
  const response = await fetch(`${API}${path}`, { headers });
  if (!response.ok) {
    const left = response.headers.get("x-ratelimit-remaining");
    throw new Error(`GitHub answered ${response.status} for ${path}${left === "0" ? " (the hourly API limit is spent)" : ""}`);
  }
  return response.json();
}

async function main(args) {
  let runId;
  let out = DEFAULT_OUT;
  for (let i = 0; i < args.length; i++) {
    if (args[i] === "--run" && args[i + 1]) runId = args[++i];
    else if (args[i] === "--out" && args[i + 1]) out = resolve(args[++i]);
    else {
      console.error("Usage: node scripts/ci-show.mjs [--run <run id>] [--out <file>]");
      process.exitCode = 2;
      return;
    }
  }
  const run = runId
    ? await github(`/actions/runs/${runId}`)
    : (await github("/actions/workflows/ci.yml/runs?branch=main&status=success&per_page=1")).workflow_runs?.[0];
  if (!run) throw new Error("no successful run of ci.yml on main");
  const { jobs } = await github(`/actions/runs/${run.id}/jobs`);
  const job = jobs.find((j) => /image/i.test(j.name));
  if (!job || job.conclusion !== "success") throw new Error(`run ${run.id} has no successful image job`);
  const annotations = await github(`/check-runs/${job.id}/annotations`);
  const notice = annotations.find((a) => a.title === "Smoke-test show");
  if (!notice) throw new Error(`run ${run.id}'s image job has no "Smoke-test show" notice`);
  const show = parseSmokeShow(notice.message);
  const problems = problemsWith(show);
  if (problems.length > 0) {
    console.error(`ci-show: run ${run.id}'s show is not fit to publish: ${problems.join("; ")}`);
    process.exitCode = 1;
    return;
  }
  const record = {
    note: "Written by scripts/ci-show.mjs from the run's Smoke-test show notice. Never edit by hand.",
    runId: run.id,
    runUrl: run.html_url,
    commit: run.head_sha,
    playedAt: job.completed_at,
    ...show,
  };
  writeFileSync(out, `${JSON.stringify(record, null, 2)}\n`);
  console.log(`ci-show: wrote ${out} from run ${run.id} (${run.head_sha.slice(0, 7)}, ${job.completed_at}): ${show.sold} of ${show.seats} sold`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2)).catch((error) => {
    console.error(`ci-show: ${error.message}`);
    process.exitCode = 1;
  });
}
