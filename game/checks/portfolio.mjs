// The game inside the portfolio's viewer (TASKS.md Step 4), where visitors play it: open the Seat Rush
// entry's deep link, check the first screen as a visitor sees it, then play the live game in the
// viewer's frame to the ticket, by pointer, with no hooks, at 1440x900 and 390x844, watching for errors,
// CSP violations and requests from the game to other sites.
//
//   npm run check:portfolio                       the live portfolio
//   npm run check:portfolio -- http://localhost:4180   a local build of the portfolio (`vite preview`)
//
// The game's CSP lets only the live portfolio frame it. Against any other origin this check rewrites
// that one directive of the game's responses to admit the origin too, and says so; every other header
// is served as deployed.

import { resolve } from "node:path";
import { launch, root } from "./lib.mjs";

const PORTFOLIO_LIVE = "https://portfolio.doctorwilddoctorwild.workers.dev";
const GAME_LIVE = "https://seat-rush.doctorwilddoctorwild.workers.dev";
const portfolio = (process.argv[2] ?? PORTFOLIO_LIVE).replace(/\/+$/, "");
const rewrite = portfolio !== PORTFOLIO_LIVE;
const results = [];
const check = (name, ok, extra = "") => {
  results.push(ok);
  console.log(`${ok ? "ok  " : "FAIL"} ${name}${extra ? `  (${extra})` : ""}`);
};
if (rewrite) console.log(`note: ${portfolio} is not the live portfolio, so the game's frame-ancestors is widened to admit it`);

const browser = await launch();
try {
  for (const [w, h] of [
    [1440, 900],
    [390, 844],
  ]) {
    const phone = w < 900;
    const context = await browser.newContext({ viewport: { width: w, height: h }, deviceScaleFactor: phone ? 2 : 1, isMobile: phone, hasTouch: phone });
    if (rewrite) {
      await context.route(`${GAME_LIVE}/**`, async (route) => {
        const response = await route.fetch();
        const headers = { ...response.headers() };
        const csp = headers["content-security-policy"];
        if (csp) headers["content-security-policy"] = csp.replace("frame-ancestors 'self'", `frame-ancestors 'self' ${portfolio}`);
        await route.fulfill({ response, headers });
      });
    }
    const p = await context.newPage();
    const problems = [];
    p.on("console", (m) => m.type() === "error" && problems.push(`console: ${m.text().slice(0, 200)}`));
    p.on("pageerror", (e) => problems.push(`page error: ${e.message}`));
    p.on("response", (r) => r.status() >= 400 && !r.url().includes("/api/") && problems.push(`${r.status()} for ${r.url()}`));
    p.on("request", (r) => {
      let from = "";
      try {
        from = r.frame().url();
      } catch {}
      if (from.startsWith(GAME_LIVE) && !r.url().startsWith(GAME_LIVE) && !r.url().startsWith("data:")) problems.push(`the game asked another site: ${r.url()}`);
    });

    await p.goto(`${portfolio}/#/integrations/seat-rush`, { waitUntil: "load" });
    await p.waitForSelector("[role=dialog] iframe", { timeout: 20_000 });
    const src = await p.locator("[role=dialog] iframe").getAttribute("src");
    check(`${w}x${h}: the deep link opens the viewer on the live game`, (src ?? "").startsWith(GAME_LIVE), src ?? "no frame");
    let frame = null;
    for (let i = 0; i < 100 && !frame; i++) {
      frame = p.frames().find((f) => f.url().startsWith(GAME_LIVE)) ?? null;
      if (!frame) await p.waitForTimeout(100);
    }
    await frame.waitForSelector("text=Join the queue", { timeout: 20_000 });
    const first = await frame.evaluate(() => ({ title: document.title, band: document.querySelector("h1")?.textContent?.trim() }));
    check(`${w}x${h}: the first screen as a visitor sees it`, first.title.startsWith("Seat Rush") && /Pocket Thunder/.test(first.band ?? ""), `${first.title}; ${first.band}`);
    check(`${w}x${h}: no hooks without ?test`, (await frame.evaluate(() => typeof window.seatRush)) === "undefined");
    await frame.evaluate(() => {
      window.__violations = [];
      document.addEventListener("securitypolicyviolation", (e) => window.__violations.push(`${e.violatedDirective} ${e.blockedURI}`));
    });
    await p.locator("[role=dialog] iframe").screenshot({ path: resolve(root, `test-results/screens/portfolio-${w}x${h}-1-first.png`) });
    const started = Date.now();
    await frame.click("text=Join the queue");
    // Skip once it shows (it never does for a place near the front), until the turn comes.
    const skip = frame.locator("text=Skip the wait");
    const take = frame.locator("button.primary", { hasText: /^Take row/ });
    let skipped = false;
    for (let i = 0; i < 600 && !(await take.isVisible()); i++) {
      if (!skipped && (await skip.isVisible())) {
        await p.waitForTimeout(1500);
        if (await skip.isVisible()) await skip.click().catch(() => {});
        skipped = true;
      }
      await p.waitForTimeout(100);
    }
    await take.click();
    await frame.locator("text=Pay 48 coins").click({ timeout: 10_000 });
    await frame.locator("text=Try again").click({ timeout: 15_000 });
    await frame.locator("text=Get your ticket").click({ timeout: 15_000 });
    await frame.waitForSelector(".ticket", { timeout: 10_000 });
    const ticketAt = (Date.now() - started) / 1000;
    await frame.waitForFunction(() => /None sold twice|seats sold in/.test(document.querySelector(".stub")?.textContent ?? ""), null, { timeout: 120_000 });
    await p.waitForTimeout(1200);
    const end = await frame.evaluate(() => ({
      code: document.querySelector(".t-code")?.textContent?.match(/Ticket\s*([A-Z0-9]{3}-[A-R]\d+)/)?.[1],
      stub: document.querySelector(".stub")?.textContent?.trim(),
      violations: window.__violations,
    }));
    await p.locator("[role=dialog] iframe").screenshot({ path: resolve(root, `test-results/screens/portfolio-${w}x${h}-2-ticket.png`) });
    check(`${w}x${h}: played to the ticket in the viewer`, /None sold twice/.test(end.stub ?? ""), `${end.code}, ticket after ${ticketAt.toFixed(0)} s; stub: ${end.stub}`);
    check(`${w}x${h}: no errors, CSP violations or requests to other sites`, problems.length + end.violations.length === 0, [...problems, ...end.violations].join("; "));
    await context.close();
  }
} finally {
  await browser.close();
}

const failed = results.filter((ok) => !ok).length;
console.log(`\n${results.length - failed} of ${results.length} checks passed in ${portfolio}'s viewer`);
if (failed) process.exitCode = 1;
