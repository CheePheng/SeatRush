# TASKS

Last updated: 2026-12-10, when this file was trimmed at the owner's request. The old Status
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
- Next: Step 3, the browser game.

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
- The invented names (Pocket Thunder, Ninefold Hall, Pretend Bank, coins) stay unless the owner
  changes them when shown the first screens.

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

## Step 4: online and on the portfolio

- Hosting: an assets-only Worker named `seat-rush` (static files only, so no Worker invocations and
  nothing billed), deployed from this machine with `npx wrangler deploy`, `WRANGLER_SEND_METRICS=false`
  and the login the portfolio uses (if it has expired, the owner clicks Allow once). `_headers` gives
  the CSP, with the portfolio in `frame-ancestors`. The shelved live config moves out of
  `wrangler.jsonc` first.
- Checks: the live page's headers; the game plays to the ticket on the live address.
- Portfolio entry, in `../WebsiteShowcase` under its own `CLAUDE.md` (the owner approves the entry
  text and the portfolio deploy, and tries the game on their phone): `meta.ts` and a static
  `thumb.jpg`, under Integrations, or in the Website showcase now that a preview wakes nothing (the
  owner picks); the portfolio's build and checks pass; in its viewer, at desktop size and 390x844,
  the game plays to the ticket with no frame or CSP errors; every claim about Seat Rush outside this
  repository is backed by a result recorded here.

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
