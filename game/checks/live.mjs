// Checks of the deployed game (TASKS.md Step 4): the live address serves this build with the headers of
// dist/_headers, opened on its own it sends the visitor to the game's portfolio entry, the game plays to
// the ticket there under ?test, and its CSP refuses a frame on any site but the portfolio (here, the
// local harness). A visitor's first screen, in the portfolio's frame, is checked by checks/portfolio.mjs.
//
//   npm run check:live                     https://seat-rush.doctorwilddoctorwild.workers.dev
//   npm run check:live -- <address>
//
// Run it after `npm run build` and the deploy: it compares the live page with dist/.

import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { HEADER_PX, SANDBOX, ALLOW, startHarness } from "./harness.mjs";
import { HARNESS, SEED, launch, root } from "./lib.mjs";

const LIVE = (process.argv[2] ?? "https://seat-rush.doctorwilddoctorwild.workers.dev").replace(/\/+$/, "");
const PORTFOLIO_ENTRY = "https://portfolio.doctorwilddoctorwild.workers.dev/#/integrations/seat-rush";
const results = [];
const check = (name, ok, extra = "") => {
  results.push(ok);
  console.log(`${ok ? "ok  " : "FAIL"} ${name}${extra ? `  (${extra})` : ""}`);
};

// ---- Headers, as dist/_headers gives them --------------------------------------------------------

/** dist/_headers as { pattern: { header: value } }. */
function builtHeaders() {
  const rules = {};
  let pattern = null;
  for (const line of readFileSync(resolve(root, "dist/_headers"), "utf8").split("\n")) {
    if (line.startsWith("#") || line.trim() === "") continue;
    if (!line.startsWith(" ")) {
      pattern = line.trim();
      rules[pattern] = {};
    } else if (pattern) {
      const at = line.indexOf(":");
      rules[pattern][line.slice(0, at).trim().toLowerCase()] = line.slice(at + 1).trim();
    }
  }
  return rules;
}

const rules = builtHeaders();
const builtHtml = readFileSync(resolve(root, "dist/index.html"), "utf8");
const assetsOf = (html) => [...html.matchAll(/(?:src|href)="\.?\/?(assets\/[^"]+)"/g)].map((m) => m[1]).sort();

const page = await fetch(`${LIVE}/`, { redirect: "manual" });
const html = await page.text();
check("the page answers 200 as HTML", page.status === 200 && (page.headers.get("content-type") ?? "").startsWith("text/html"), `${page.status} ${page.headers.get("content-type")}`);
check("it is this build (the same hashed files)", JSON.stringify(assetsOf(html)) === JSON.stringify(assetsOf(builtHtml)), assetsOf(html).join(", "));
for (const [name, value] of Object.entries(rules["/*"] ?? {})) {
  check(`page header ${name}`, page.headers.get(name) === value, page.headers.get(name) ?? "missing");
}
const js = assetsOf(builtHtml).find((a) => a.endsWith(".js"));
const asset = await fetch(`${LIVE}/${js}`);
check("a hashed file is cached for a year", asset.status === 200 && asset.headers.get("cache-control") === rules["/assets/*"]?.["cache-control"], asset.headers.get("cache-control") ?? "missing");
check("a hashed file has the page's CSP too", asset.headers.get("content-security-policy") === rules["/*"]?.["content-security-policy"]);
const missing = await fetch(`${LIVE}/no-such-page`, { redirect: "manual" });
check("an unknown path is a 404", missing.status === 404, String(missing.status));
const index = await fetch(`${LIVE}/index.html`, { redirect: "manual" });
check("/index.html redirects to /", [307, 308].includes(index.status) && index.headers.get("location") === "/", `${index.status} ${index.headers.get("location")}`);

// ---- In the browser ---------------------------------------------------------------------------------

const browser = await launch();
const harness = await startHarness();
try {
  const watch = (p, problems) => {
    p.on("console", (m) => m.type() === "error" && problems.push(`console: ${m.text()}`));
    p.on("pageerror", (e) => problems.push(`page error: ${e.message}`));
    p.on("response", (r) => r.status() >= 400 && problems.push(`${r.status()} for ${r.url()}`));
    p.on("request", (r) => !r.url().startsWith(LIVE) && !r.url().startsWith("data:") && problems.push(`request to another site: ${r.url()}`));
  };

  // Opened on its own, as a visitor might: the game lives in the portfolio, so the address sends the
  // visitor to its entry there, whose viewer frames the game.
  {
    const context = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2 });
    const p = await context.newPage();
    await p.goto(`${LIVE}/`);
    await p.waitForURL(PORTFOLIO_ENTRY, { timeout: 20_000 }).catch(() => {});
    check("opened on its own, it sends the visitor to the portfolio's entry", p.url() === PORTFOLIO_ENTRY, p.url());
    const src = await p
      .locator("[role=dialog] iframe")
      .getAttribute("src", { timeout: 20_000 })
      .catch(() => null);
    check("there, the portfolio's viewer frames the game", (src ?? "").startsWith(LIVE), src ?? "no frame");
    await context.close();
  }

  // The whole game by pointer, at a fixed seed, with the hooks to wait on.
  for (const [w, h] of [
    [390, 844],
    [1440, 900],
  ]) {
    const context = await browser.newContext({ viewport: { width: w, height: h }, deviceScaleFactor: w < 900 ? 2 : 1 });
    const p = await context.newPage();
    const problems = [];
    watch(p, problems);
    await p.goto(`${LIVE}/?test&seed=${SEED}`);
    await p.evaluate(() => {
      window.__violations = [];
      document.addEventListener("securitypolicyviolation", (e) => window.__violations.push(`${e.violatedDirective} ${e.blockedURI}`));
    });
    const stage = (want, timeout = 60_000) =>
      p.waitForFunction((w) => w.includes(window.seatRush.show()?.visitor.stage) && w.some((x) => document.querySelector(`.app.screen-${x}`)), [want].flat(), { timeout, polling: 50 });
    await p.click("text=Join the queue");
    await stage("queued", 20_000);
    await p.waitForTimeout(3000);
    const skip = await p.$("text=Skip the wait");
    if (skip) await skip.click();
    await stage("turn");
    await p.click("button.primary");
    await stage("held", 10_000);
    await p.click("text=Pay 48 coins");
    await stage("timedOut", 10_000);
    await p.click("text=Try again");
    await stage("paid", 10_000);
    await p.click("text=Get your ticket");
    await p.waitForSelector(".app.screen-ticket");
    await p.waitForFunction(() => !!window.seatRush.show().result, null, { timeout: 120_000, polling: 100 });
    await p.waitForTimeout(1200);
    const end = await p.evaluate(() => {
      const show = window.seatRush.show();
      const r = show.result;
      return {
        ticket: show.visitor.ticket?.code,
        settledBy: show.visitor.settledBy,
        sold: `${r.sold} of ${r.seats}`,
        checks: [r.secondTicketsRefused, r.seatLedgerMismatches, r.chargedTwice, r.chargesWithoutTicketOrRefund, r.ticketsWithoutOneCharge, r.outOfOrderAdmissions],
        stub: document.querySelector(".stub")?.textContent?.trim(),
        violations: window.__violations,
      };
    });
    await p.screenshot({ path: resolve(root, `test-results/screens/live-${w}x${h}-ticket.png`) });
    check(
      `${w}x${h}: played to the ticket`,
      !!end.ticket && end.settledBy === "retry" && end.checks.every((c) => c === 0),
      `ticket ${end.ticket}, ${end.sold} sold, checks ${end.checks.join("/")}; stub: ${end.stub}`,
    );
    check(`${w}x${h}: no errors, CSP violations, failed requests or other sites`, problems.length + end.violations.length === 0, [...problems, ...end.violations].join("; "));
    await context.close();
  }

  // Framed by another site (the harness on localhost): the CSP must refuse it.
  {
    const context = await browser.newContext({ viewport: { width: 390, height: 844 + HEADER_PX } });
    const p = await context.newPage();
    const refused = [];
    p.on("console", (m) => /frame-ancestors/.test(m.text()) && refused.push(m.text()));
    await p.goto(`${HARNESS}/?w=390&h=844&src=${encodeURIComponent(`${LIVE}/`)}`);
    await p.waitForTimeout(2500);
    const frameAttrs = await p.evaluate(() => {
      const f = document.querySelector("iframe");
      return { sandbox: f?.getAttribute("sandbox"), allow: f?.getAttribute("allow") };
    });
    const drawn = await Promise.all(p.frames().filter((f) => f.url().startsWith(LIVE)).map((f) => f.$("main").catch(() => null)));
    check("framed by another site, the game is refused", refused.length > 0 && drawn.every((m) => m === null), refused[0]?.slice(0, 140) ?? "no refusal logged");
    check("(the harness frames it as the portfolio does)", frameAttrs.sandbox === SANDBOX && frameAttrs.allow === ALLOW);
    await context.close();
  }
} finally {
  await browser.close();
  harness.close();
}

const failed = results.filter((ok) => !ok).length;
console.log(`\n${results.length - failed} of ${results.length} live checks passed against ${LIVE}`);
if (failed) process.exitCode = 1;
