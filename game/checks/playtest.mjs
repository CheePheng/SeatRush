// Five play-tests (TASKS.md Step 3: "after 5 play-tests the feel numbers ... are tuned"). Five players
// with human reading and tapping times play the built game in the installed Edge or Chrome, each timed
// from Join to the ticket, against the flow in ARCHITECTURE Section 15 (ticket at about 0:39 from place
// 184, about 50 s a game, about 35 s with Skip, about 65 s at worst: place 361, no Skip). Then the
// queue and the hold run on a CPU slowed 1, 4 and 6 times (roughly a mid-range and a low-end phone),
// for frame times, long tasks and whether the show's clock keeps up.
//
//   npm run playtest                  (after npm run build)
//   npm run playtest -- smooth        only the slowed-CPU runs
//
// The players' places are chosen, not left to chance: the seeds are found by running the show's model
// to doors open. Results go to test-results/playtests.json (smoothness.json for `smooth` alone).

import { writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { createServer } from "vite";
import { launch, open, problemsOf, root, startServers, waitStage } from "./lib.mjs";

const SECOND = 1000;
const only = process.argv[2];

/** How long a player looks at each screen before acting (ms). retry null: waits for the bank. */
const PACE = {
  quick: { join: 1500, skip: null, take: 1500, pay: 1200, retry: 1500, ticket: 1200 },
  normal: { join: 2500, skip: null, take: 2500, pay: 2000, retry: 2500, ticket: 2000 },
  slow: { join: 5000, skip: null, take: 5000, pay: 4000, retry: null, ticket: 4000 },
};

const PLAYERS = [
  { name: "Quick tapper", place: 120, pace: PACE.quick, how: "pointer" },
  { name: "Skipper", place: 250, pace: { ...PACE.normal, skip: 1500 }, how: "pointer" },
  { name: "Map picker", place: 184, pace: PACE.normal, how: "map" },
  { name: "Last in line", place: 361, pace: PACE.normal, how: "pointer" },
  { name: "Keyboard, slow reader, waits for the bank", place: 200, pace: PACE.slow, how: "keyboard" },
];

// ---- Seeds for chosen places, from the model itself ----------------------------------------------

async function seedsForPlaces(places) {
  const vite = await createServer({ root, server: { middlewareMode: true }, appType: "custom", logLevel: "warn" });
  try {
    const { Show } = await vite.ssrLoadModule("/src/model/show.ts");
    const { SETTINGS } = await vite.ssrLoadModule("/src/settings.ts");
    const wanted = new Map(places.map((p) => [p, null]));
    for (let seed = 1; seed < 20_000 && [...wanted.values()].includes(null); seed++) {
      const show = new Show(SETTINGS, seed);
      show.advance(SETTINGS.queue.doorsOpenAtMs + 50);
      const place = show.visitor.place;
      if (wanted.has(place) && wanted.get(place) === null) wanted.set(place, seed);
    }
    return wanted;
  } finally {
    await vite.close();
  }
}

// ---- One play ------------------------------------------------------------------------------------

/** Records, in the page, every change of the visitor's step or the screen, with the time it was seen. */
async function startLog(frame) {
  await frame.evaluate(() => {
    window.__log = [];
    let last = "";
    window.__logTimer = setInterval(() => {
      const show = window.seatRush.show();
      const screen = [...document.querySelector(".app").classList].find((c) => c.startsWith("screen-"))?.slice(7) ?? "?";
      const v = show?.visitor;
      const key = `${v?.stage}|${screen}|${show?.doorsOpen}|${!!show?.result}|${show?.speed}`;
      if (key === last) return;
      last = key;
      window.__log.push({
        t: performance.now(),
        stage: v?.stage ?? "first",
        screen,
        doorsOpen: !!show?.doorsOpen,
        result: !!show?.result,
        speed: show?.speed ?? 1,
        showNow: show?.now ?? 0,
        wall: show?.wall ?? 0,
        sold: show?.sold ?? 0,
        free: show?.free ?? 0,
      });
    }, 20);
  });
}

async function play(browser, player) {
  const s = await open(browser, { w: 390, h: 844, seed: player.seed });
  const { page, frame } = s;
  const p = player.pace;
  const wait = (ms) => page.waitForTimeout(ms);
  const tabTo = async (pattern, max = 14) => {
    for (let i = 0; i < max; i++) {
      await page.keyboard.press("Tab");
      const text = await frame.evaluate(() => (document.activeElement?.getAttribute("aria-label") ?? document.activeElement?.textContent ?? "").trim());
      if (pattern.test(text)) return;
    }
    throw new Error(`Tab never reached ${pattern}`);
  };
  const act = async (pointerSelector, keyPattern) => {
    if (player.how === "keyboard") {
      await tabTo(keyPattern);
      await page.keyboard.press("Enter");
    } else {
      await frame.click(pointerSelector);
    }
  };
  const notes = [];
  await startLog(frame);

  await wait(p.join);
  await act("text=Join the queue", /Join the queue/);
  await waitStage(frame, "waiting");
  await waitStage(frame, ["queued", "turn"]);
  if (p.skip !== null) {
    await wait(2500 + p.skip); // the doors banner, then reading the queue
    const skip = await frame.$("text=Skip the wait");
    if (skip) await skip.click();
    else notes.push("Skip was not showing");
  }
  await waitStage(frame, "turn", 120 * SECOND);
  await wait(p.take);
  if (player.how === "map") {
    // Opens the middle centre block (or the one with most seats free), then picks its best free seat.
    const block = await frame.evaluate(() => {
      const show = window.seatRush.show();
      if (show.freeInBlock(4) > 0) return 4;
      return [...Array(9).keys()].sort((a, b) => show.freeInBlock(b) - show.freeInBlock(a))[0];
    });
    await frame.click(`path.block-hit >> nth=${block}`);
    await frame.waitForSelector(".seat-grid");
    await wait(3000);
    for (let tries = 0; tries < 4; tries++) {
      const seat = await frame.$(".seat-button.free");
      if (!seat) break;
      await seat.click();
      try {
        await waitStage(frame, "held", 1500);
        break;
      } catch {
        notes.push("a seat picked on the grid was taken first");
        await wait(1500);
      }
    }
  } else {
    await act("button.primary", /^Take row/);
  }
  await waitStage(frame, "held", 10 * SECOND);
  await wait(p.pay);
  await act("text=Pay 48 coins", /Pay 48 coins/);
  await waitStage(frame, ["paying", "checking", "paid", "timedOut"], 10 * SECOND);
  await waitStage(frame, ["timedOut", "paid"], 20 * SECOND);
  const timedOut = (await frame.evaluate(() => window.seatRush.show().visitor.stage)) === "timedOut";
  if (timedOut && p.retry !== null) {
    await wait(p.retry);
    await act("text=Try again", /Try again/);
  }
  await waitStage(frame, "paid", 40 * SECOND);
  await wait(p.ticket);
  await act("text=Get your ticket", /Get your ticket/);
  await frame.waitForSelector(".app.screen-ticket");
  await frame.waitForFunction(() => !!window.seatRush.show().result, null, { timeout: 120 * SECOND, polling: 100 });
  await wait(200);

  const out = await frame.evaluate(() => {
    clearInterval(window.__logTimer);
    const show = window.seatRush.show();
    const v = show.visitor;
    return {
      log: window.__log,
      place: v.place,
      firstEstimateMs: v.firstEstimateMs,
      firstBasis: v.firstBasis,
      skipped: v.skipped,
      seat: v.seat,
      seatRank: show.hall.rank[v.seat],
      fellBack: v.fellBack,
      settledBy: v.settledBy,
      retryFoundCharge: v.retryFoundCharge,
      botTries: v.botTries.length,
      ticket: v.ticket?.code,
      result: show.result,
      soldOutWall: show.soldOutWall,
      doorsOpenWall: show.doorsOpenWall,
    };
  });
  const problems = await problemsOf(s);
  await s.context.close();
  return { ...out, notes, problems };
}

/** Turns a play's log into the timings to compare with Section 15. */
function summarise(player, r) {
  const at = (pred) => r.log.find(pred);
  const join = at((e) => e.stage === "waiting");
  const doors = at((e) => e.doorsOpen);
  const turn = at((e) => e.stage === "turn");
  const held = at((e) => e.stage === "held");
  const paying = at((e) => e.stage === "paying");
  const settled = r.log.findLast((e) => e.stage === "timedOut" || e.stage === "checking" || e.stage === "paying") ?? paying;
  const paid = at((e) => e.stage === "paid");
  const ticket = at((e) => e.screen === "ticket");
  const result = at((e) => e.result);
  const s = (e) => (e && join ? Number(((e.t - join.t) / SECOND).toFixed(1)) : null);
  const soldBetween = (a, b) => (a && b ? b.sold - a.sold : null);
  return {
    player: player.name,
    seed: player.seed,
    place: r.place,
    firstEstimateS: r.firstEstimateMs === null ? null : Number((r.firstEstimateMs / SECOND).toFixed(1)),
    firstBasis: r.firstBasis,
    queueS: turn && doors ? Number(((turn.t - doors.t) / SECOND).toFixed(1)) : null,
    skipped: r.skipped,
    seatsLeftAtTurn: turn?.free ?? null,
    seat: r.seat,
    seatRank: r.seatRank,
    fellBack: !!r.fellBack,
    seatsSoldWhilePaying: soldBetween(paying, paid),
    botsThatTriedYourSeat: r.botTries,
    settledBy: r.settledBy,
    at: { doors: s(doors), turn: s(turn), held: s(held), pay: s(paying), lastWaitingScreen: s(settled), paid: s(paid), ticket: s(ticket), resultShown: s(result) },
    joinToTicketS: s(ticket),
    joinToResultS: s(result),
    resultReadyAtTicket: !!(result && ticket && result.t <= ticket.t + 100),
    showSoldOutAfterDoorsS: r.soldOutWall === null ? null : Number(((r.soldOutWall - r.doorsOpenWall) / SECOND).toFixed(1)),
    sold: r.result ? `${r.result.sold} of ${r.result.seats}` : null,
    checks: r.result
      ? [r.result.secondTicketsRefused, r.result.seatLedgerMismatches, r.result.chargedTwice, r.result.chargesWithoutTicketOrRefund, r.result.ticketsWithoutOneCharge, r.result.outOfOrderAdmissions].join("/")
      : null,
    notes: r.notes,
    problems: r.problems,
  };
}

// ---- The queue on a slowed CPU --------------------------------------------------------------------

async function smoothness(browser, seed, rate) {
  const s = await open(browser, { w: 390, h: 844, seed });
  const { page, frame } = s;
  const cdp = await page.context().newCDPSession(page);
  await cdp.send("Emulation.setCPUThrottlingRate", { rate });
  await frame.click("text=Join the queue");
  await waitStage(frame, "queued", 20 * SECOND);
  // From doors open, 8 s of the queue; then, after Skip, the hold while the bank stalls (the hall
  // fills with ink and bots' tries pulse on your seat).
  const queue = await measureFrames(frame, 8 * SECOND);
  await frame.click("text=Skip the wait");
  await waitStage(frame, "turn", 60 * SECOND);
  await frame.click("button.primary");
  await waitStage(frame, "held", 10 * SECOND);
  await frame.click("text=Pay 48 coins");
  await waitStage(frame, "paying", 10 * SECOND);
  const hold = await measureFrames(frame, 4 * SECOND);
  const problems = await problemsOf(s);
  await s.context.close();
  return { cpuSlowdown: rate, queue, hold, problems };
}

async function measureFrames(frame, ms) {
  return frame.evaluate(async (ms) => {
    const frames = [];
    const longTasks = [];
    const po = new PerformanceObserver((list) => {
      for (const e of list.getEntries()) longTasks.push(Math.round(e.duration));
    });
    try {
      po.observe({ type: "longtask", buffered: false });
    } catch {
      // not supported
    }
    const show = window.seatRush.show();
    const wall0 = show.wall;
    const t0 = performance.now();
    await new Promise((done) => {
      let last = t0;
      const tick = (now) => {
        frames.push(now - last);
        last = now;
        if (now - t0 < ms) requestAnimationFrame(tick);
        else done();
      };
      requestAnimationFrame(tick);
    });
    po.disconnect();
    const sorted = [...frames].sort((a, b) => a - b);
    const q = (x) => Number(sorted[Math.min(sorted.length - 1, Math.floor(x * sorted.length))].toFixed(1));
    return {
      frames: frames.length,
      fps: Number((frames.length / ((performance.now() - t0) / 1000)).toFixed(1)),
      medianMs: q(0.5),
      p95Ms: q(0.95),
      worstMs: Number(sorted.at(-1).toFixed(1)),
      over50ms: frames.filter((f) => f > 50).length,
      longTasks: longTasks.length,
      longestTaskMs: longTasks.length ? Math.max(...longTasks) : 0,
      showClockKeptUpPct: Number((((show.wall - wall0) / (performance.now() - t0)) * 100).toFixed(1)),
    };
  }, ms);
}

const describe = (m) =>
  `${m.fps} fps, frame median ${m.medianMs} ms, p95 ${m.p95Ms} ms, worst ${m.worstMs} ms, ${m.over50ms} frames over 50 ms, ${m.longTasks} long tasks (longest ${m.longestTaskMs} ms), show clock ran ${m.showClockKeptUpPct}% of real time`;

// ---- Run --------------------------------------------------------------------------------------------

const seeds = await seedsForPlaces([...PLAYERS.map((p) => p.place), 300]);
for (const p of PLAYERS) p.seed = seeds.get(p.place);
console.log(`seeds by place: ${[...seeds].map(([pl, sd]) => `${pl}→${sd}`).join(", ")}`);

const browser = await launch();
const servers = await startServers();
const plays = [];
const smooth = [];
try {
  for (const player of only === "smooth" ? [] : PLAYERS) {
    const started = Date.now();
    const r = await play(browser, player);
    const sum = summarise(player, r);
    plays.push(sum);
    console.log(`\n${player.name} (seed ${sum.seed}, place ${sum.place}, ${((Date.now() - started) / 1000).toFixed(0)} s of real time)`);
    console.log(`  first estimate ${sum.firstEstimateS} s (${sum.firstBasis}); queue ${sum.queueS} s${sum.skipped ? " with Skip" : ""}; ${sum.seatsLeftAtTurn} seats left at the turn`);
    console.log(`  seat rank ${sum.seatRank}${sum.fellBack ? " (fell back)" : ""}; ${sum.seatsSoldWhilePaying} seats sold while paying; ${sum.botsThatTriedYourSeat} bots tried your seat; settled by ${sum.settledBy}`);
    console.log(`  at (s from Join): ${Object.entries(sum.at).map(([k, v]) => `${k} ${v}`).join(", ")}`);
    console.log(`  Join to ticket ${sum.joinToTicketS} s; to the result ${sum.joinToResultS} s; show sold out ${sum.showSoldOutAfterDoorsS} s after doors; ${sum.sold}; checks ${sum.checks}`);
    for (const n of sum.notes) console.log(`  note: ${n}`);
    for (const n of sum.problems) console.log(`  PROBLEM: ${n}`);
  }
  for (const rate of [1, 4, 6]) {
    const m = await smoothness(browser, seeds.get(300), rate);
    smooth.push(m);
    console.log(`\nCPU slowed ${rate} times\n  queue: ${describe(m.queue)}\n  hold:  ${describe(m.hold)}`);
    for (const n of m.problems) console.log(`  PROBLEM: ${n}`);
  }
} finally {
  await browser.close();
  await servers.close();
}

writeFileSync(resolve(root, only === "smooth" ? "test-results/smoothness.json" : "test-results/playtests.json"), JSON.stringify({ at: new Date().toISOString(), plays, smooth }, null, 2));
if ([...plays, ...smooth].some((x) => x.problems.length)) process.exitCode = 1;
