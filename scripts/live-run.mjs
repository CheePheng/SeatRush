#!/usr/bin/env node
// M9's live run on Cloudflare (TASKS.md, M9, as re-planned in Step 2): the test show and two wakes that start no
// show, with the stop times and what the engine reports about itself, printed as GitHub Actions notices for the
// record (nothing else of a run can be read without the account). Each wake counts against the day's 45 minutes,
// about 15 minutes in all, so the deploy workflow runs it only when asked: a commit message with [live-check], or
// the owner's workflow_dispatch. It needs CLOUDFLARE_API_TOKEN and CLOUDFLARE_ACCOUNT_ID for wrangler.
//
//   node scripts/live-run.mjs <base URL>
//
// 1. Wake 1: POST /wake, then GET /status every 2 s until the engine is ready; scripts/play.mjs plays the test
//    show. With the show over, an engineer view stays open: GET /engine/stats and /status every 5 s, and
//    `wrangler containers instances` every 20 s, until no instance runs (M9: within 7 minutes of the show's end).
// 2. Wakes 2 and 3: POST /wake, ready, and no show; the same watch (M9: stopped within 4 minutes of the wake).
// Each wake's time, start to ready, is the Durable Object's own (/status latestWakeMs).
// Exit code 1 if a step fails or a stop comes later than M9 allows.

import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { jsonFrom, REPOSITORY, wrangler } from "./cleanup-images.mjs";

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const seconds = (ms) => `${(ms / 1000).toFixed(1)} s`;
/** Instance states that mean a container still runs (wrangler 4.171.0's list). */
const RUNNING = new Set(["provisioning", "running", "unhealthy", "stopping"]);

function annotate(level, title, text) {
  if (process.env.GITHUB_ACTIONS === "true") {
    console.log(`::${level} title=${title}::${String(text).replace(/%/g, "%25").replace(/\r/g, "%0D").replace(/\n/g, "%0A")}`);
  } else {
    console.log(`${level}: ${title}: ${text}`);
  }
}

let failed = false;
function fail(title, text) {
  failed = true;
  annotate("error", title, text);
}

async function main(base) {
  const origin = new URL(base).origin;
  const api = async (method, path) => {
    const init = { method, signal: AbortSignal.timeout(30_000) };
    if (method === "POST") Object.assign(init, { headers: { Origin: origin, "Content-Type": "application/json" }, body: "{}" });
    const response = await fetch(`${origin}/api/v1${path}`, init);
    const text = await response.text();
    let body = null;
    try {
      body = JSON.parse(text);
    } catch {
      body = null;
    }
    return { status: response.status, body };
  };
  const status = async () => (await api("GET", "/status")).body ?? {};

  const apps = jsonFrom(wrangler(["containers", "list", "--json"]));
  const app = apps.find((entry) => String(entry?.image ?? "").includes(`/${REPOSITORY}:`));
  if (!app) throw new Error(`no container app runs ${REPOSITORY}: ${JSON.stringify(apps)}`);
  const instances = () => jsonFrom(wrangler(["containers", "instances", app.id, "--json"]));

  const before = await status();
  if (before.engine !== "asleep" || before.boxOffice !== "open" || (before.budget?.usedTodayMs ?? 0) > 20 * 60_000) {
    throw new Error(`not started: the engine must be asleep with 25 minutes of the day left (${JSON.stringify(before)})`);
  }

  /**
   * POST /wake, then /status every 2 s until ready; the Durable Object's measured wake. A wake the object stops for
   * not being ready in 90 s (the first on a new host may fetch the image) is reported and tried once more.
   */
  async function wake(label) {
    for (let attempt = 1; ; attempt++) {
      const started = Date.now();
      const answer = await api("POST", "/wake");
      if (answer.status !== 202 && answer.status !== 200) {
        throw new Error(`${label}: POST /wake answered ${answer.status} ${JSON.stringify(answer.body)}`);
      }
      let now = await status();
      while (now.engine === "waking" && Date.now() - started < 150_000) {
        await sleep(2_000);
        now = await status();
      }
      if (now.engine === "ready") return { started, readyMs: Date.now() - started, wakeMs: now.latestWakeMs };
      const text = `the engine was ${now.engine} ${seconds(Date.now() - started)} after POST /wake`;
      if (attempt >= 2) throw new Error(`${label}: ${text}, on the second try too`);
      annotate("warning", `${label} not ready`, `${text}; trying once more`);
      for (let waited = 0; (await status()).engine !== "asleep" && waited < 60_000; waited += 5_000) await sleep(5_000);
    }
  }

  /** The engineer view left open: until no instance runs, polling stats and status, and the instances. */
  async function watchStop(label, from, limitMs, stats) {
    let asleepAt = null;
    let stoppedAt = null;
    let lastInstances = 0;
    const seen = [];
    while (Date.now() - from < limitMs + 5 * 60_000) {
      if (stats) await api("GET", "/engine/stats");
      if (asleepAt === null && (await status()).engine === "asleep") asleepAt = Date.now();
      if (Date.now() - lastInstances >= 20_000) {
        lastInstances = Date.now();
        const list = instances();
        const states = list.map((instance) => instance.state).join("/") || "none";
        if (seen.at(-1) !== states) seen.push(states);
        if (!list.some((instance) => RUNNING.has(instance.state))) {
          stoppedAt = Date.now();
          break;
        }
      }
      await sleep(5_000);
    }
    const text = `asleep in /status ${asleepAt === null ? "never" : seconds(asleepAt - from)}, no instance running in ` +
      `\`wrangler containers instances\` ${stoppedAt === null ? "never" : seconds(stoppedAt - from)} (polled every 20 s; ` +
      `states seen: ${seen.join(" > ")})`;
    if (stoppedAt === null || stoppedAt - from > limitMs) fail(`${label} stop`, `over ${seconds(limitMs)}: ${text}`);
    else annotate("notice", `${label} stop`, text);
  }

  // Wake 1 and the test show.
  const first = await wake("wake 1");
  const play = spawnSync(process.execPath, [fileURLToPath(new URL("./play.mjs", import.meta.url)), origin],
    { encoding: "utf8", timeout: 25 * 60_000 });
  const showEnded = Date.now();
  const playLines = (play.stdout + play.stderr).split("\n").filter((line) => /result |ok {4}|FAILED|stopped|POST \/shows ->/.test(line));
  if (play.status === 0) annotate("notice", "Test show (scripts/play.mjs)", playLines.join("\n"));
  else fail("Test show (scripts/play.mjs)", `exit ${play.status}\n${(play.stdout + play.stderr).split("\n").slice(-30).join("\n")}`);
  const stats = await api("GET", "/engine/stats");
  annotate("notice", "Engine report after the show", `GET /engine/stats ${stats.status}: runtime ` +
    `${JSON.stringify(stats.body?.stats?.runtime ?? null)}; uptimeMs ${stats.body?.stats?.uptimeMs}, shows ` +
    `${stats.body?.stats?.showsEnded}, seatRequestP95Ms ${stats.body?.stats?.seatRequestP95Ms}`);
  await watchStop("Wake 1 (the show)", showEnded, 7 * 60_000, true);

  // Wakes 2 and 3, with no show.
  const wakes = [first];
  for (const label of ["Wake 2 (no show)", "Wake 3 (no show)"]) {
    const next = await wake(label);
    wakes.push(next);
    await watchStop(label, next.started, 4 * 60_000, false);
  }

  const after = await status();
  const trace = await (await fetch("https://www.cloudflare.com/cdn-cgi/trace", { signal: AbortSignal.timeout(10_000) })).text();
  annotate("notice", "Wakes and the Durable Object", `wake times (start to ready, the Durable Object's): ` +
    `${wakes.map((w) => w.wakeMs).join(", ")} ms (ready in /status after ${wakes.map((w) => seconds(w.readyMs)).join(", ")}); ` +
    `typicalWakeMs ${after.typicalWakeMs} of ${after.wakesMeasured}; hostColo ${after.hostColo}; used today ` +
    `${after.budget?.usedTodayMs} ms; container app ${app.name} (${app.id}); public URL ${origin}`);
  annotate("notice", "For the owner's log search", `this run's requests came from ${/^ip=(.*)$/m.exec(trace)?.[1] ?? "?"} ` +
    "(a GitHub runner); search the dashboard logs for it");
}

const base = process.argv[2];
if (!base) {
  console.error("Usage: node scripts/live-run.mjs <base URL>");
  process.exitCode = 2;
} else {
  main(base).then(() => {
    if (failed) process.exitCode = 1;
  }, (error) => {
    fail("Live run stopped", error instanceof Error ? error.message : String(error));
    process.exitCode = 1;
  });
}
