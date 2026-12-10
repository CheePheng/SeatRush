// What the browser checks (run.mjs) and the play-tests (playtest.mjs) share: the servers, the browser,
// the harness page with the game framed in it, and waiting for a step of the game.

import { mkdirSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright-core";
import { preview } from "vite";
import { HEADER_PX, startHarness } from "./harness.mjs";

export const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
export const SHOTS = resolve(root, "test-results/screens");
export const GAME = "http://localhost:4173";
export const HARNESS = "http://localhost:5174";
/** A fixed seed (that of the engine show in ac7e9a3's CI run), so the checks see the same bots' plans each run. */
export const SEED = 278627;
mkdirSync(SHOTS, { recursive: true });

/** `vite preview` of dist/ (with dist/_headers) and the frame harness; close() stops both. */
export async function startServers() {
  const server = await preview({ root, preview: { port: 4173, strictPort: true, host: "localhost" }, logLevel: "warn" });
  const harness = await startHarness();
  return {
    async close() {
      await server.close();
      harness.close();
    },
  };
}

export async function launch() {
  for (const channel of ["msedge", "chrome"]) {
    try {
      return await chromium.launch({ channel });
    } catch {
      // try the next one
    }
  }
  throw new Error("neither Edge nor Chrome could be started");
}

/** Opens the harness at a frame size, with the game at a seed, and watches errors and the network. */
export async function open(browser, { w = 390, h = 844, reduce = false, query = "", seed = SEED } = {}) {
  const context = await browser.newContext({
    viewport: { width: w, height: h + HEADER_PX },
    reducedMotion: reduce ? "reduce" : "no-preference",
    deviceScaleFactor: w < 900 ? 2 : 1,
  });
  const page = await context.newPage();
  const problems = [];
  const requests = [];
  page.on("console", (m) => {
    if (m.type() === "error") problems.push(`console: ${m.text()}`);
  });
  page.on("pageerror", (e) => problems.push(`page error: ${e.message}`));
  page.on("request", (r) => requests.push(r.url()));
  page.on("response", (r) => {
    if (r.status() >= 400) problems.push(`${r.status()} for ${r.url()}`);
  });
  const src = `${GAME}/?test&seed=${seed}${query}`;
  await page.goto(`${HARNESS}/?w=${w}&h=${h}&src=${encodeURIComponent(src)}`);
  const frame = await waitForFrame(page);
  await frame.waitForSelector("main");
  await frame.evaluate(() => {
    window.__violations = [];
    document.addEventListener("securitypolicyviolation", (e) => window.__violations.push(`${e.violatedDirective} ${e.blockedURI}`));
  });
  return { context, page, frame, problems, requests };
}

export async function waitForFrame(page) {
  for (let i = 0; i < 100; i++) {
    const f = page.frames().find((x) => x.url().startsWith(GAME));
    if (f) return f;
    await page.waitForTimeout(50);
  }
  throw new Error("the game's frame never loaded");
}

/** Waits until the visitor reaches a step and the page has drawn it (the screen's class is on .app). */
export async function waitStage(frame, want, timeout = 90_000) {
  const wanted = Array.isArray(want) ? want : [want];
  await frame.waitForFunction(
    (w) => w.includes(window.seatRush.show()?.visitor.stage ?? "first") && w.some((x) => document.querySelector(`.app.screen-${x}`)),
    wanted,
    { timeout, polling: 50 },
  );
}

export async function shoot(page, name, settle = 250) {
  const el = await page.$("iframe");
  await page.waitForTimeout(settle);
  await el.screenshot({ path: resolve(SHOTS, `${name}.png`) });
}

/** Errors, CSP violations and requests to other sites seen while a page was open. */
export async function problemsOf({ problems, requests, frame }) {
  const violations = await frame.evaluate(() => window.__violations).catch(() => []);
  const all = [...problems, ...violations.map((v) => `CSP: ${v}`)];
  for (const u of requests.filter((u) => !u.startsWith(GAME) && !u.startsWith(HARNESS) && !u.startsWith("data:"))) {
    all.push(`request to another site: ${u}`);
  }
  return all;
}
