// Browser checks for the game (TASKS.md Step 3, "Done when"), on the built files (run `npm run build`
// first), in the installed Edge or Chrome through playwright-core. The game is served by `vite
// preview` with dist/_headers (so the real CSP applies) and framed cross-origin by checks/harness.mjs.
//
//   npm run check                every check
//   npm run check -- <name> ...  only the checks whose names start with one of these
//
// Screenshots go to test-results/screens/ (gitignored), to be checked by eye. Exit code 1 if a check
// fails.

import { writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { SHOTS, launch, open, problemsOf, root, shoot, startServers, waitStage } from "./lib.mjs";

const only = process.argv.slice(2);
const results = [];
const facts = [];

// ---- Helpers ----------------------------------------------------------------------------------

async function finish(t, s) {
  const problems = await problemsOf(s);
  if (problems.length) t.fail(problems.join("\n      "));
}

async function check(name, body) {
  if (only.length && !only.some((o) => name.startsWith(o))) return;
  const t = {
    notes: [],
    failures: [],
    fail(m) {
      this.failures.push(m);
    },
    ok(cond, m) {
      if (!cond) this.failures.push(m);
    },
    note(m) {
      this.notes.push(m);
    },
  };
  const started = Date.now();
  try {
    await body(t);
  } catch (e) {
    t.failures.push(`threw: ${e.message.split("\n")[0]}`);
  }
  const ok = t.failures.length === 0;
  results.push({ name, ok });
  console.log(`${ok ? "ok  " : "FAIL"} ${name} (${((Date.now() - started) / 1000).toFixed(1)} s)`);
  for (const n of t.notes) console.log(`      ${n}`);
  for (const f of t.failures) console.log(`      ${f}`);
}

/** Plays from the first screen to the ticket by pointer, screenshotting the four screens. */
async function playByPointer(frame, page, shotPrefix) {
  await frame.click("text=Join the queue");
  await waitStage(frame, "waiting");
  if (shotPrefix) await shoot(page, `${shotPrefix}-1b-waiting`, 900);
  await waitStage(frame, "queued");
  await page.waitForTimeout(3000); // past the doors banner, so the queue itself shows
  if (shotPrefix) await shoot(page, `${shotPrefix}-2-queue`);
  const skip = await frame.$("text=Skip the wait");
  if (skip) await skip.click();
  await waitStage(frame, "turn");
  if (shotPrefix) await shoot(page, `${shotPrefix}-3-seat-map`);
  await frame.click("button.primary");
  await waitStage(frame, "held");
  await frame.click("text=Pay 48 coins");
  await waitStage(frame, "timedOut", 10_000);
  await frame.click("text=Try again");
  await waitStage(frame, "paid", 10_000);
  await frame.click("text=Get your ticket");
  await frame.waitForSelector(".ticket");
}

// ---- The checks -------------------------------------------------------------------------------

const browser = await launch();
const servers = await startServers();

try {
  for (const [w, h] of [
    [390, 844],
    [844, 390],
    [1440, 900],
  ]) {
    for (const reduce of [false, true]) {
      const tag = `${w}x${h}-${reduce ? "reduced" : "motion"}`;
      await check(`screens ${tag}`, async (t) => {
        const s = await open(browser, { w, h, reduce });
        await shoot(s.page, `${tag}-1-first`);
        await playByPointer(s.frame, s.page, tag);
        await s.frame.evaluate(() => {
          while (!window.seatRush.show().result) window.seatRush.skipTime(500);
        });
        await shoot(s.page, `${tag}-4-ticket`, 1200);
        if (reduce) {
          const anims = await s.frame.evaluate(() =>
            document.getAnimations().map((a) => `${a.animationName ?? a.transitionProperty ?? "?"} ${a.effect?.getTiming().duration}`),
          );
          const long = anims.filter((a) => !/ (\d+)$/.test(a) || Number(a.split(" ").pop()) > 120);
          t.ok(long.length === 0, `animations in reduced motion: ${long.join(", ")}`);
          t.ok((await s.frame.$(".crowd")) === null, "the crowd is drawn in reduced motion");
        }
        await finish(t, s);
        await s.context.close();
      });
    }
  }

  await check("keyboard only, 390x844, to the ticket", async (t) => {
    const s = await open(browser, { w: 390, h: 844 });
    const { page, frame } = s;
    await page.evaluate(() => window.scrollTo(0, 120));
    const focused = () => frame.evaluate(() => {
      const a = document.activeElement;
      const style = a ? getComputedStyle(a) : null;
      return { text: (a?.getAttribute("aria-label") ?? a?.textContent ?? "").trim().slice(0, 60), tag: a?.tagName, outline: style ? `${style.outlineStyle} ${style.outlineWidth}` : "" };
    });
    const tabTo = async (pattern, max = 12) => {
      const trail = [];
      for (let i = 0; i < max; i++) {
        await page.keyboard.press("Tab");
        const f = await focused();
        trail.push(`${f.tag}:${f.text.slice(0, 24)}`);
        if (pattern.test(f.text)) return f;
      }
      throw new Error(`Tab never reached ${pattern}: ${trail.join(" | ")}`);
    };
    // Tab itself may scroll the harness to show what it focuses, as browsers do. The game's own focus
    // moves must not: before each key that changes the screen, the harness is scrolled so the top of
    // the frame is hidden, and it must stay there.
    const scrolled = [];
    const press = async (key, waitFor) => {
      await page.evaluate(() => window.scrollTo(0, 120));
      if (key) await page.keyboard.press(key);
      if (waitFor) await waitFor();
      await page.waitForTimeout(350);
      const y = await page.evaluate(() => window.scrollY);
      if (y !== 120) scrolled.push(`${key} on the way to "${(await focused()).text}" scrolled the harness to ${y}`);
    };
    let f = await tabTo(/How it works/);
    t.ok(f.outline === "solid 3px", `focus ring on How it works: ${f.outline}`);
    f = await tabTo(/Join the queue/);
    t.ok(f.outline === "solid 3px", `focus ring on Join the queue: ${f.outline}`);
    await press("Enter", () => waitStage(frame, "waiting"));
    await waitStage(frame, "queued");
    f = await tabTo(/Skip the wait/);
    await press("Enter", () => waitStage(frame, "turn"));
    f = await focused();
    t.ok(/Your turn/.test(f.text), `focus at your turn is on "${f.text}"`);
    // The map is one tab stop: arrows move between blocks, Enter opens one, then the seats.
    f = await tabTo(/free$/, 2);
    await page.keyboard.press("ArrowRight");
    f = await focused();
    t.ok(/^Front right/.test(f.text), `ArrowRight on the map reached "${f.text}"`);
    await page.keyboard.press("ArrowLeft");
    await press("Enter");
    f = await focused();
    t.ok(/^Row [A-F], seat \d+, /.test(f.text), `opening a block focused "${f.text}"`);
    await shoot(page, "390x844-block", 300);
    await page.keyboard.press("End");
    f = await focused();
    t.ok(/seat 16,/.test(f.text), `End in the grid reached "${f.text}"`);
    const stops = await frame.evaluate(() => [...document.querySelectorAll("[tabindex='0']")].length);
    t.note(`tab stops with tabindex 0 in the open block: ${stops}`);
    // Back to the whole hall, and take the suggested seat with the main button.
    await page.keyboard.press("Shift+Tab");
    await page.keyboard.press("Shift+Tab");
    f = await focused();
    if (/Back to the whole hall/.test(f.text)) await page.keyboard.press("Enter");
    f = await tabTo(/^Take row/, 14);
    await press("Enter", () => waitStage(frame, "held"));
    f = await focused();
    t.ok(/^Row [A-R], seat \d+$/.test(f.text), `focus at the hold is on "${f.text}"`);
    f = await tabTo(/Pay 48 coins/, 4);
    await press("Enter", () => waitStage(frame, "paying"));
    await press(null, () => waitStage(frame, "timedOut", 10_000));
    f = await focused();
    t.ok(/Your bank timed out/.test(f.text), `focus at the timeout is on "${f.text}"`);
    f = await tabTo(/Try again/, 4);
    await press("Enter", () => waitStage(frame, "paid", 10_000));
    f = await tabTo(/Get your ticket/, 4);
    await press("Enter", () => frame.waitForSelector(".ticket"));
    f = await focused();
    t.ok(/Your ticket/.test(f.text), `focus at the ticket is on "${f.text}"`);
    // The panel: Tab reaches its control with a visible ring; Escape closes it and focus comes back.
    f = await tabTo(/See how it works/, 6);
    await press("Enter");
    f = await focused();
    t.ok(/How Seat Rush works/.test(f.text), `the panel opened with focus on "${f.text}"`);
    await shoot(page, "390x844-panel", 300);
    f = await tabTo(/^Close$/, 3);
    t.ok(f.outline === "solid 3px", `focus ring on the panel's Close: ${f.outline}`);
    await press("Escape");
    f = await focused();
    t.ok(/See how it works/.test(f.text), `after Escape focus is on "${f.text}"`);
    t.ok(scrolled.length === 0, scrolled.join("; "));
    await finish(t, s);
    await s.context.close();
  });

  await check("pointer, 390x844, to the ticket", async (t) => {
    const s = await open(browser, { w: 390, h: 844 });
    await s.page.evaluate(() => window.scrollTo(0, 120));
    // Every message the status region announces, and every page title, in order.
    await s.frame.evaluate(() => {
      window.__said = [];
      window.__titles = [document.title];
      const region = document.querySelector("[role=status]");
      new MutationObserver(() => {
        const text = region.textContent.trim();
        if (text && window.__said.at(-1) !== text) window.__said.push(text);
      }).observe(region, { childList: true, characterData: true, subtree: true });
      new MutationObserver(() => {
        if (window.__titles.at(-1) !== document.title) window.__titles.push(document.title);
      }).observe(document.querySelector("title"), { childList: true, characterData: true, subtree: true });
    });
    await playByPointer(s.frame, s.page, null);
    await s.page.waitForTimeout(300);
    const v = await s.frame.evaluate(() => {
      const x = window.seatRush.show().visitor;
      return { settledBy: x.settledBy, found: x.retryFoundCharge, code: x.ticket?.code, said: window.__said, titles: window.__titles };
    });
    t.ok(v.settledBy === "retry" && v.found, `settled by ${v.settledBy}, found ${v.found}`);
    t.note(`ticket ${v.code}`);
    t.note(`status region said: ${v.said.map((m) => `"${m}"`).join(", ")}`);
    t.note(`page titles: ${v.titles.map((m) => `"${m}"`).join(", ")}`);
    t.ok(v.said.some((m) => m.startsWith("Doors open. You're number")), "no doors message");
    t.ok(v.said.some((m) => m.startsWith("Your turn. Suggested seat")), "no turn message");
    t.ok(v.said.some((m) => m.startsWith("Your ticket:")), "no ticket message");
    t.ok(new Set(v.titles).size >= 6, "the page title doesn't follow the steps");
    const scrollY = await s.page.evaluate(() => window.scrollY);
    t.ok(scrollY === 120, `the harness page scrolled to ${scrollY} (it was 120)`);
    await finish(t, s);
    await s.context.close();
  });

  await check("Skip hiding with focus sends focus to the queue heading", async (t) => {
    const s = await open(browser, { w: 390, h: 844 });
    const { page, frame } = s;
    await frame.click("text=Join the queue");
    await waitStage(frame, "queued");
    await frame.focus("text=Skip the wait");
    await frame.waitForFunction(() => !document.querySelector(".queue .action button"), null, { timeout: 60_000, polling: 50 });
    await page.waitForTimeout(100);
    const f = await frame.evaluate(() => ({ tag: document.activeElement?.tagName, text: document.activeElement?.textContent?.trim() }));
    t.note(`when Skip hid, focus was on ${f.tag} "${f.text}"`);
    t.ok(f.tag === "H1" && /ahead of you/.test(f.text ?? ""), "focus didn't go to the queue heading");
    await finish(t, s);
    await s.context.close();
  });

  await check("end screens through the test hooks", async (t) => {
    const ends = [
      ["turn-lost", async (fr) => { await waitStage(fr, "turn"); await fr.evaluate(() => window.seatRush.runOutOfTime()); await waitStage(fr, "turnLost"); }],
      ["hold-lost", async (fr) => { await waitStage(fr, "turn"); await fr.click("button.primary"); await waitStage(fr, "held"); await fr.evaluate(() => window.seatRush.runOutOfTime()); await waitStage(fr, "holdLost"); }],
      ["hold-lost-refunded", async (fr) => { await waitStage(fr, "turn"); await fr.click("button.primary"); await fr.click("text=Pay 48 coins"); await waitStage(fr, "timedOut", 10_000); await fr.evaluate(() => window.seatRush.runOutOfTime()); await waitStage(fr, "holdLost"); }],
      ["sold-out", async (fr) => { await waitStage(fr, "queued"); await fr.evaluate(() => window.seatRush.sellOut()); await waitStage(fr, "soldOut"); }],
    ];
    for (const [name, reach] of ends) {
      const s = await open(browser, { w: 390, h: 844 });
      await s.frame.click("text=Join the queue");
      await waitStage(s.frame, "queued");
      const skip = await s.frame.$("text=Skip the wait");
      if (skip && name !== "sold-out") await skip.click();
      await reach(s.frame);
      await s.frame.evaluate(() => {
        while (!window.seatRush.show().result) window.seatRush.skipTime(500);
      });
      await s.page.waitForTimeout(300);
      const text = await s.frame.$eval("h1", (h) => h.textContent);
      t.note(`${name}: "${text}"`);
      await shoot(s.page, `end-${name}`);
      await finish(t, s);
      await s.context.close();
    }
  });

  await check("hidden 90 s mid-hold keeps the hold and its time", async (t) => {
    const s = await open(browser, { w: 390, h: 844 });
    const { frame } = s;
    await frame.click("text=Join the queue");
    await waitStage(frame, "queued");
    const skip = await frame.$("text=Skip the wait");
    if (skip) await skip.click();
    await waitStage(frame, "turn");
    await frame.click("button.primary");
    await waitStage(frame, "held");
    const setHidden = (hidden) =>
      frame.evaluate((h) => {
        Object.defineProperty(document, "hidden", { configurable: true, get: () => h });
        Object.defineProperty(document, "visibilityState", { configurable: true, get: () => (h ? "hidden" : "visible") });
        document.dispatchEvent(new Event("visibilitychange"));
      }, hidden);
    const left = () => frame.evaluate(() => {
      const show = window.seatRush.show();
      return { left: show.visitor.holdEndsAt - show.now, stage: show.visitor.stage, sold: show.sold };
    });
    await setHidden(true);
    const before = await left();
    await frame.waitForTimeout(90_000);
    const during = await left();
    await setHidden(false);
    await frame.waitForTimeout(500);
    const after = await left();
    t.note(`held for ${(before.left / 1000).toFixed(2)} s when hidden, ${(during.left / 1000).toFixed(2)} s after 90 s hidden; seats sold ${before.sold} then ${during.sold}`);
    t.ok(during.stage === "held" && after.stage === "held", `stage after hiding: ${during.stage}, ${after.stage}`);
    t.ok(Math.abs(during.left - before.left) < 1, `the hold's time moved by ${during.left - before.left} ms while hidden`);
    t.ok(during.sold === before.sold, "the show moved while hidden");
    t.ok(after.left < before.left && before.left - after.left < 1500, "the hold's clock didn't resume");
    await finish(t, s);
    await s.context.close();
  });

  await check("tabular figures and sizes", async (t) => {
    const s = await open(browser, { w: 390, h: 844 });
    // Section 15 asks for the tabular-figures check: whether each font's digits keep one width with
    // font-variant-numeric: tabular-nums. Recorded, not required: the big numbers stand alone on their
    // line, so a width change moves nothing else.
    const widths = await s.frame.evaluate(async () => {
      await document.fonts.ready;
      const measure = (cls, fontWeight) => {
        const el = document.createElement("p");
        el.className = cls;
        el.style.position = "absolute";
        el.style.fontVariantNumeric = "tabular-nums";
        if (fontWeight) el.style.fontWeight = fontWeight;
        document.body.append(el);
        const out = {};
        for (const text of ["111", "888"]) {
          el.textContent = text;
          out[text] = Number(el.getBoundingClientRect().width.toFixed(2));
        }
        el.remove();
        return out;
      };
      const loaded = [...document.fonts].filter((f) => f.status === "loaded").map((f) => `${f.family} ${f.weight}`);
      return { big: measure("big-number"), text: measure("lead", "700"), loaded };
    });
    t.note(`Big Shoulders 900 at 112 px with tabular-nums: "111" ${widths.big["111"]} px, "888" ${widths.big["888"]} px: ${widths.big["111"] === widths.big["888"] ? "tabular" : "not tabular"}`);
    t.note(`Atkinson Hyperlegible Next 700 at 19 px with tabular-nums: "111" ${widths.text["111"]} px, "888" ${widths.text["888"]} px: ${widths.text["111"] === widths.text["888"] ? "tabular" : "not tabular"}`);
    t.note(`fonts loaded: ${widths.loaded.join(", ")}`);
    t.ok(widths.loaded.length === 3, "not all three font files loaded");
    facts.push({ tabular: widths });
    await finish(t, s);
    await s.context.close();
  });
} finally {
  await browser.close();
  await servers.close();
}

writeFileSync(resolve(root, "test-results/check-results.json"), JSON.stringify({ at: new Date().toISOString(), results, facts }, null, 2));
const failed = results.filter((r) => !r.ok);
console.log(`\n${results.length - failed.length} of ${results.length} checks passed; screenshots in ${SHOTS}`);
if (failed.length) process.exitCode = 1;
