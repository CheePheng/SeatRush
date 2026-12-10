# TASKS

Last updated: 2026-12-11, with Step 4's deploy. Trimmed the same day at the owner's request. The old Status
entries, the Verified, Review and Found logs of M1 to M7 and the done milestones are in git history
(`git show 7c2916b:TASKS.md`); `ARCHITECTURE.md`, the code and the tests cite those sections by name.

## Status

- M1 to M7 are done (2026-12-03 to 2026-12-09): the engine (Java 25, Spring Boot 4.2, PostgreSQL 18
  in the same container), the Worker and its Durable Object, run locally, and CI. M1 to M6 had
  independent reviews; each problem they found was reproduced, then fixed. Public repository:
  https://github.com/CheePheng/SeatRush (MIT).
- Step 2 (M8a + M9) is closed: the native engine image and its CI job; the Worker's 45-minute daily
  budget and new `/status` facts; the deploy job, the placeholder page, `check-live.mjs`,
  `cleanup-images.mjs` and `live-run.mjs` (2026-12-09; shelved since, below). On 2026-12-10 the engine
  report began reading each runtime fact on its own (in the native image one missing bean had
  blanked the collectors too; `RuntimeFactsTests` fail on the old way), the image check began
  reading the report after its show, and `ARCHITECTURE.md` was brought in line (D4, D5, D15, D22,
  D24, D28; Sections 4, 5, 8, 9 with the image as built, 10, 11, 12, 13 and 14; Appendix A).
  Section 9 had listed two engine settings that were never set (`spring.threads.virtual.enabled`,
  `spring.main.keep-alive`); it now says so.
- CI green on f874e7d (2026-12-10, https://github.com/CheePheng/SeatRush/actions/runs/48497166156):
  266 engine tests and 1 integration test on Testcontainers `postgres:18`, 180 Vitest, 46 `node
  --test`; the image built in 276 s on 4 CPUs, answered ready 992 ms after `docker run` (engine
  started in 0.201 s), and its smoke-test show sold 432 of 432 seats with no seat sold twice and no
  payment charged twice; the container's peak memory over start-up and the show was 176 MiB, with
  5.09 s of CPU (`--memory=1g`, no CPU limit). Locally the same tree's `clean verify` passed
  (15:31 to 15:36, 266 and 1).
- 2026-12-10: the owner made the demo static (D39): the game will run in the visitor's browser,
  hosted as plain files, and the engine runs only in CI, which builds the native image and plays a
  whole show in it on every push. The deploy job is gone from `ci.yml`; the Worker, the Durable
  Object, `deploy.yml`, `check-live.mjs`, `cleanup-images.mjs`, `live-run.mjs` and the placeholder
  page are shelved, not deleted, and their tests still run. Nothing is deployed.
- 72236eb's CI run (https://github.com/CheePheng/SeatRush/actions/runs/48503702938) failed in the
  image job: the build stopped after 23 s, before the native compile (6 min 45 s on 0cc1dc8). Its
  cause went unreported: without `pipefail` (GitHub's default shell is `bash -e`) the build step's
  `if` tested `tee`'s exit code, so the failed build passed and only `docker run` failed, finding no
  image. The step now sets `pipefail`; under `bash -e` here, a failing stand-in build now reaches the
  step's error annotation.
- CI green on ac7e9a3 (2026-12-10, https://github.com/CheePheng/SeatRush/actions/runs/48505355788):
  266 engine tests and 1 integration test, 180 Vitest, 46 `node --test`; the image built in 399 s
  (0cc1dc8's step took 405 s, so Section 9's 245-295 s is no longer the whole range), 581 MiB,
  ready 843 ms after `docker run` (native start 0.318 s); its show sold 432 of 432 with
  `chargedTwice` 0, peak 180 MiB with 7.80 s of CPU, `docker stop` 307 ms. 72236eb's failure was
  transient (the same inputs built on the retry); its cause is not known.
- a31f1ad's CI run (48517301903) failed: the image build stopped after 34 s, when the Maven
  Wrapper's one download of Maven failed ("curl: Failed to fetch ... apache-maven-3.10.2-bin.zip");
  the game's steps passed. 72236eb's build stopped at the same point, so probably for the same
  reason. 9ff19df fetches Maven in a Dockerfile step of its own with up to four tries, 15 s apart.
  Its run 48518742074 passed (09:50 to 09:56 UTC): the image built in 291 s, ready 793 ms after
  `docker run` (native start 0.324 s); its show (seed 29622) sold 432 of 432 with every money and
  seat check 0, peak 177 MiB with 5.61 s of CPU, `docker stop` 269 ms.
- Step 3 done (2026-12-10, below): the game in `game/`, its model's tests, its browser checks
  (12 of 12), five play-tests and `scripts/ci-show.mjs`. The feel numbers stay as planned.
- Step 4 (2026-12-11, below): the game is played in the portfolio, under Integrations, which the
  owner approved: https://portfolio.doctorwilddoctorwild.workers.dev/#/integrations/seat-rush (10 of
  10 in its viewer, live). Its own address, which the viewer frames, sends visitors there (18 of 18
  live checks). Left: the owner tries it on their phone.
- 6906d08's CI run (48598326246) failed in the image job: all four tries of the Maven download, 15 s
  apart, failed at once ("curl: Failed to fetch ... apache-maven-3.10.2-bin.zip"); the engine tests
  and the game's steps passed. The image build now gives the wrapper's curl a `~/.curlrc`: up to 8
  retries with backoff (honouring Retry-After) within 4 minutes, with its error shown; the step runs
  twice. With it, 83eac5b's run 48600885590 passed (17:06 to 17:14 UTC): the image built in 387 s,
  ready 1,047 ms after `docker run` (native start 0.322 s); its show (seed 850740) sold 432 of 432
  with every money and seat check 0, peak 178 MiB with 7.08 s of CPU, `docker stop` 287 ms.

## Owner decisions in force

The decisions in `CLAUDE.md`, and these:

- 2026-12-10: the static demo (`CLAUDE.md`, D39). It ends what only a live engine needed: the
  spending limits and the budget alert, the API token and the two secrets, the 45-minute daily
  awake budget, the location hint and deploys from GitHub Actions (their terms are in this file's
  history, at 0cc1dc8).
- 2026-12-09: the rest is done in steps, each one builder session that runs its own checks, with no
  separate review. M8b, M12, M13 and `native.yml` are dropped; the page and the README publish no
  load-test numbers.
- 2026-12-09: commits use GitHub's noreply address. Agents do not change the git identity, rewrite
  history or edit `CLAUDE.md` unless the owner asks (on 2026-12-10 they asked for the trim and the
  static demo).
- 2026-12-10: the owner left the names and the look to Claude, who kept them: Pocket Thunder,
  Ninefold Hall, Pretend Bank, coins, and the look of Step 3's screenshots.
- 2026-12-11: the game lives in the portfolio, not on its own ("just keep it in portfolio").
  Opened on its own address, it sends the visitor to its portfolio entry; the README links that
  entry. The address stays, as the one the portfolio's viewer frames.

## Settled by the design

- Java 25, Spring Boot 4.2.0, the Maven Wrapper, PostgreSQL 18 inside the container, the native
  image, tests on real PostgreSQL without Docker here (D1, D5 to D11, D29).
- Payments: one `settle()` for the bank's answer, the retry, the callback and the reconciler; void
  tombstones; Pretend Bank on its own loopback port and pool (D13, D36, D37, 6.4).
- The game: `ARCHITECTURE.md` Section 15 and Appendix A (the copy deck), written for the live game;
  Step 3 keeps what a static game needs.
- Shelved since 2026-12-10 (D39): the live hosting on Cloudflare (D2 to D4, D22 to D28, D35, and
  Sections 4, 9's "Waking and stopping", 10 and 13's deploy). Its code and tests stay in `worker/`.

## Step 2 (M8a + M9): closed 2026-12-10

Done: the native engine image and its CI job, the check inside it and its smoke-test show (Status),
which is the proof the demo links to. Dropped with the live engine (D39): the first deploy and M9's
live checks.

## Step 3: the game, in the browser

The owner approves the invented names and the look from the first-screen screenshots (one copy
file holds the names).

Do: `game/` (Vite, TypeScript, Preact), built to static files; self-hosted font subsets; the copy
file from Appendix A, cut to what a static game shows; the hall drawing (SVG). The show runs in the
browser: a small model with the engine's rules and the numbers of `shared/show-settings.json` (the
queue with an honest wait estimate, the gate, bots taking seats, the visitor's turn, a hold with
its timer and More time, a first payment that times out, a retry that finds the charge, so the
visitor is charged once, and the ticket). The crowd's moves may instead be replayed from a real
show the engine played (`scripts/play.mjs` sees its whole stream; record one with its date, commit
and machine), if that stays simple. The screens: first screen, waiting room and queue with Skip
(focus moves to the queue heading before Skip hides), doors open, the map and seat grid with the
suggested seat, the hold sheet, paying with Try again, the ticket, the result, sold out, and turn
or hold ran out; the show pauses while the page is hidden; focus moves with `preventScroll`;
reduced motion; a screen-reader status region and page titles; a cross-origin frame harness with
the portfolio's sandbox attributes. A short "How it works" panel says what runs where in plain
words: the show here runs in your browser; the Java engine behind its rules is tested and built on
GitHub, where it plays a whole show on every push. It shows that show's numbers (seats sold, none
sold twice, no payment charged twice) with the date and the run's link, taken from CI by a script,
never typed in.

Done when:

- screenshots at 390x844, 844x390 and 1440x900 of the first screen, the queue, the seat map and the
  ticket, in normal and reduced motion, inside the cross-origin frame, are checked by eye;
- no console errors or CSP violations, and the network log shows the page's own files only;
- focus moves do not scroll the harness page; Tab reaches the main button and the panel's control,
  with the focus ring visible;
- the gzipped JS size, the tabular-figures check and the crowd-strip decision at 390 px are
  recorded (Section 15);
- a browser check plays the whole flow at 390x844 by keyboard only and by pointer, to the ticket;
  each end screen is reached through test hooks and screenshotted; hiding the page 90 s mid-hold
  finds the hold still yours with the same time left; a reduced-motion run has no animation;
- after 5 play-tests the feel numbers (360 waiting, 12 a second, 8 times) are tuned in
  `shared/show-settings.json` and recorded with the measured show lengths.

### Built 2026-12-10, and what is left

- `game/` is its own npm package (Vite 8, TypeScript 7, Preact 11). `src/model/` is the show: the
  hall and seat ranks of `Hall.java`, the seeded shuffle at doors open, the gate (12 a second,
  40 choosing, free seats above buyers choosing), the wait estimate of 6.2 (gate rate for the
  first 2 s, then the last 10 s), bots as Section 8 plans them (think 1-4 s, first pick at u
  squared of a snapshot refreshed each second, 3 attempts, 8 in 100 payments staged), holds with
  More time, Pretend Bank by idempotency key (staged first payment: the money is taken, the answer
  is late, the retry finds it; the bank's message settles it 16 s after Pay if nobody retries; a
  hold lost after paying is refunded) and the end-of-show check from the seat records, tickets and
  charges. 18 Vitest tests, among them four whole shows (seed 278627 included) with every check 0,
  at most 12 admissions in any second, the same places for the same seed, Skip keeping the order.
  The model's step is 10 ms; an admission is timed at its token's due time, which the first gate
  test caught (13 in 990 ms when timed at the step).
- Model runs on this PC (2026-12-10, a scripted visitor who waits 5 s, then pays and retries,
  6 seeds): sold out in 43.0 to 46.1 s of wall time, bots tried taken seats 50 to 83 times,
  29 to 40 payments retried. ac7e9a3's CI show (seed 278627): 83 and 36.
- The panel's CI numbers come from `game/src/ci-show.json`, written by `scripts/ci-show.mjs` from
  the run's "Smoke-test show" notice (three API calls; it refuses a show with any money or seat
  check above 0 or an unfinished check; 3 `node --test` tests). Now: run 48518742074 (9ff19df).
- Copy: `game/src/copy.ts` holds every word and the four names. Lines of Appendix A that spoke of
  a live server now say what is true of the static game (ARCHITECTURE.md 15, "As built in Step 3").
- Browser checks (`npm run check`, 12 of 12 on 2026-12-10, Edge 158 on Windows 11, on the
  build, served by `vite preview` with `dist/_headers` and framed by `checks/harness.mjs` on
  another origin with the portfolio's sandbox): screenshots of the first screen, waiting room,
  queue, seat map and ticket at 390x844, 844x390 and 1440x900, in normal and reduced motion, plus
  the open block, the panel and the four end screens, checked by eye; no console errors, CSP
  violations, failed requests or requests to another site; keyboard only to the ticket (one tab
  stop for the map, arrows between blocks, Home and End in the seat grid, focus on the headings at
  your turn, the hold, the timeout and the ticket, focus rings 3 px, Escape returns focus) and
  the game's own focus moves never scrolled the harness page (it was scrolled to 120 before each);
  pointer to the ticket with the status region and the page titles recorded; Skip hiding with
  focus sends it to the queue heading; the end screens reached through `?test` hooks; hidden 90 s
  mid-hold, the hold kept 119.99 s and no seat sold meanwhile; in reduced motion no animation
  longer than 120 ms and no crowd.
- Recorded for Section 15: gzipped, the JS is 21.71 kB (21.17 kB before the canvas crowd), the
  CSS 3.51 kB and the HTML 0.53 kB; the three WOFF2 subsets are 39.1 kB. Tabular figures: Big
  Shoulders 900 has none ("111" is 97.11 px, "888" 174.39 px at 112 px, with `tabular-nums`),
  Atkinson Hyperlegible Next 700 has them (36.03 px each at 19 px); the big numbers stay in Big
  Shoulders because each stands alone on its line, left-aligned, so a change of width moves
  nothing else. Crowd strip at 390 px: one dot per
  buyer, a snake of 12 lanes of 29 (348 buyers) from the gate, the rest as "N bots behind you";
  rows that wrapped made dots streak across the grid, so each lane runs back the other way; hidden
  in reduced motion.
- Play-tests (`npm run playtest`, 2026-12-10, Edge 158 on this PC, the build at 390x844 in
  the harness): five players with set reading and tapping times, each place chosen through a seed
  found by running the model to doors open. Times from Join; "result" is when the stub shows the
  end-of-show check, which waits for the show to sell out.

  | Player | Place | Queue | Ticket | Result | Sold out after doors |
  |---|---|---|---|---|---|
  | Quick tapper (1.2-1.5 s a screen) | 120 | 9.9 s | 23.1 s | 46.3 s | 43.2 s |
  | Skipper (Skip 1.5 s after the doors banner) | 250 | 6.1 s | 22.9 s | 33.2 s | 30.2 s |
  | Map picker (opens a block, picks a seat) | 184 | 15.3 s | 35.2 s | 46.5 s | 43.5 s |
  | Last in line, no Skip | 361 | 30.0 s | 46.7 s | 51.9 s | 48.9 s |
  | Keyboard only, 4-5 s a screen, waits for the bank | 200 | 16.6 s | 48.8 s | 48.1 s | 45.1 s |

  Every show sold 432 of 432 with every check 0; for the four who did not skip, the first estimate
  was within 0.1 s of the wait; the bank's message settled the player who did not retry 16 s
  after Pay. Against Section 15 (ticket at 0:39 from place 184, about 50 s a game, about 35 s with
  Skip, about 65 s at worst), the place-184 ticket came at 35 s and its result at 46.5 s, Skip
  gave 33 s and the worst case 52 s. So the feel numbers stay: 360 waiting, 12 a second, Skip at 8 times
  (`shared/show-settings.json` unchanged, so the engine is untouched). The longest wait is on the
  stub for an early place (23 s at place 120, the show still selling), so its line now reads
  "Still selling… N seats left." rather than "Selling the last seats…", which was untrue with
  200 left.
- Frame times on a slowed CPU (the same script, CDP CPU throttling, 8 s of the queue from place
  300, then 4 s of the hold after Skip and Pay; headless, so frames are not capped at 60 a second):
  with the crowd as SVG circles, each with a CSS transition, 10 s of the queue at 4 times ran 22.5
  frames a second with 62 long tasks (longest 255 ms) and the show's clock at 78% of real time,
  and the main thread was 58% busy at full speed, mostly restyling and repainting. With the dots
  drawn on a canvas by one loop the queue had at most 2 long tasks (64 ms), but in five runs at 6
  times the hold had 1 to 10 long tasks (longest 330 ms); a trace of it put painting first
  (1,171 ms in 3 s), as the seats' 300 ms fill fades kept the hall repainting every frame. With seats filling at once, the
  final build had no long task in the queue or the hold at 4 or 6 times (one run each, and three
  more of the hold at 6 times), at most one frame over 50 ms, and the show's clock at 100%.
- CI builds the game and runs its model tests; the browser checks and play-tests run here only.

## Step 4: online and on the portfolio

- Hosting, done 2026-12-11: the assets-only Worker `seat-rush` (`wrangler.jsonc` names `game/dist`
  and nothing else, so no Worker invocations and nothing billed), deployed from this machine with
  `npx wrangler deploy` (wrangler 4.171.0, `WRANGLER_SEND_METRICS=false`, the portfolio's login):
  version 3260a8ef-b5d6-4fb3-ac11-b1c2e4cad4e4, at https://seat-rush.doctorwilddoctorwild.workers.dev.
  The shelved live config moved to `wrangler.live.jsonc` (the shelved `deploy.yml` passes it with
  `-c`, and `worker/test/cpu.test.ts` reads it); 180 Vitest, the typecheck and 49 `node --test`
  pass.
- Checks, 2026-12-11 (`npm run check:live` in `game/`, Edge 158): 19 of 19. The page and a hashed
  file carry exactly the headers of `dist/_headers` (the CSP with the portfolio in
  `frame-ancestors`, a year's cache on `/assets/*`); the live page is this build (the same hashed
  files); an unknown path is a 404 and `/index.html` redirects to `/`; a visitor's first screen
  loads with no hooks, errors or requests to other sites; at 390x844 and 1440x900 the game plays to
  the ticket by pointer (ticket 3W4-C11, 432 of 432 sold, every check 0) with no errors or CSP
  violations; framed by another site (the local harness, with the portfolio's sandbox and allow
  attributes), the browser refuses it under `frame-ancestors`.
- Portfolio entry, in `../WebsiteShowcase` under its own `CLAUDE.md` (the owner approves the entry
  text and the portfolio deploy, and tries the game on their phone): `meta.ts` and a static
  `thumb.jpg`, under Integrations, or in the Website showcase now that a preview wakes nothing (the
  owner picks); the portfolio's build and checks pass; in its viewer, at desktop size and 390x844,
  the game plays to the ticket with no frame or CSP errors; every claim about Seat Rush outside this
  repository is backed by a result recorded here.
- Portfolio entry, 2026-12-11: `meta.ts` and a `thumb.jpg` of the live game's bank-timeout screen,
  under Integrations; the portfolio's build and checks pass. Before the deploy,
  `npm run check:portfolio -- http://localhost:4180` against its local build (`vite preview`, the
  game's `frame-ancestors` widened in the browser only): 6 of 6 (3NA-B17 after 12 s, U3W-A12 after
  11 s). The owner approved the text and the deploy; the portfolio went live as version
  2aac8777-c3dd-4480-858d-28ba7a5fd01c. `npm run check:portfolio` against the live portfolio, with the
  game's own headers: 6 of 6. At 1440x900 and 390x844 the deep link `#/integrations/seat-rush` opens
  the viewer on the live game, which plays to the ticket by pointer (PVX-A15 after 10 s, 3PR-D18
  after 13 s) with no errors or CSP violations. The portfolio's own Integrations check passes against
  the live site too (on its second try: the first timed out on a fixed 400 ms wait for the viewer to
  close).
- Only in the portfolio, 2026-12-11 (Owner decisions): opened on its own address, outside any frame,
  the game sends the visitor to its portfolio entry (`game/src/main.tsx`; ARCHITECTURE.md, As built
  in Step 4); the README links the entry. Deployed as version f660c9ee-5413-42b3-a0dd-1e5315246506;
  18 model tests and 12 of 12 local browser checks pass (local addresses are not forwarded).
  `npm run check:live`: 18 of 18. It now checks the forward and that the portfolio's viewer frames the
  game there, in place of the first screen at the bare address. Its first run, about a minute after
  the deploy, failed those two: the browser stayed on the game's address, probably still served the
  old page. `npm run check:portfolio` now also checks the first screen as a visitor sees it, that no
  hooks are exposed and that the game asks no other site for anything (it sees the game's five
  requests, all to its own address): 10 of 10 (7CC-D6 after 13 s, RKW-A9 after 11 s).
  The portfolio's viewer then dropped its "Open in a new tab" for Seat Rush, which could only reopen
  the entry (`viewerOnly` in its `meta.ts`; the owner approved; portfolio version
  86796b39-a886-4856-97ca-96872a6adb85). Against the live portfolio, its Integrations check confirms
  the button is gone for Seat Rush and kept for Bothways at 1440 and 390, and
  `npm run check:portfolio`: 10 of 10 (UDC-A2 after 13 s, XCK-E11 after 12 s).

## Carried over from M1 to M7 (still open)

- Step 3 (M4): races and taken seats are often 0 in a show, as in CI's (`races` 0), so the panel's
  numbers must read well at 0.
- M8b was dropped: the bank's connector keeps Tomcat's 200 threads, and requests run on Tomcat's
  platform threads, not virtual ones (Section 9). zonky 2.2.3 exists; the tests use 2.2.2.
- The items that only a live engine needed (limit screens, `/state` timing, `play.mjs` against a
  sleeping engine) were dropped with it (this file's history, at 0cc1dc8).

## Working here

- New PowerShell windows: `Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass`, then
  `. .\scripts\env.ps1`. Quote `-D` arguments with dots; `-Dtest` takes `Class#method*` patterns,
  comma-separated; `Select-Object -First N` stops Maven early (write to a file); `cmd /c` needs
  `.\mvnw.cmd`.
- A forced stop of the dev engine leaves `postgres` processes (the next run stops them); starting it
  from the tools needs a background launcher ("Found in M6"); delete `.wrangler/state` for a clean dev
  object. `npm test -- --reporter=default` shows Vitest's console output.
- Git Bash: `python3` is the Store stub; `grep -c $'\r'` miscounts (use `git ls-files --eol`). The
  public API gives no CI job logs: CI prints notices, read through the check runs' annotations.

## How a step is recorded

Verified results go into Status with the commands, numbers and dates; `ARCHITECTURE.md` changes
where a finding changes a decision, with the reason. Never fabricate, round up or hand-edit a
number; if something was not run, say so. LF endings; nothing from `.private/` in a tracked file.

## Later (not planned)

- "Save ticket"; a "Break it" show with one protection switched off, to show what it prevents.
- Run the engine live again, with the shelved Worker, Durable Object and `deploy.yml`: it needs the
  owner's API token, the two secrets and the spending limits (this file's history, at 0cc1dc8).
