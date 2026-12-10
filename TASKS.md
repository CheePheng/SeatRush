# TASKS

Last updated: 2026-12-10, when this file was trimmed at the owner's request. The old Status
entries, the Verified, Review and Found logs of M1 to M7 and the done milestones are in git history
(`git show 7c2916b:TASKS.md`); `ARCHITECTURE.md`, the code and the tests cite those sections by name.

## Status

- M1 to M7 are done (2026-12-03 to 2026-12-09): the engine (Java 25, Spring Boot 4.2, PostgreSQL 18
  in the same container), the Worker and its Durable Object, run locally, and CI. M1 to M6 had
  independent reviews; each problem they found was reproduced, then fixed. Public repository:
  https://github.com/CheePheng/SeatRush (MIT).
- Step 2 (M8a + M9) is built, short of the first deploy: the native engine image and its CI job;
  the Worker's 45-minute daily budget and new `/status` facts; the deploy job, the placeholder page,
  `check-live.mjs`, `cleanup-images.mjs` and `live-run.mjs` (2026-12-09). On 2026-12-10 the engine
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
- Nothing is deployed: the deploy job passes with "Deploy skipped" until the secrets exist.
- Next: the first deploy once the owner adds the secrets; then Steps 3 and 4.

## Owner decisions in force

The decisions in `CLAUDE.md`, and these (all 2026-12-09 unless dated):

- Nothing is spent past the $5 plan. Before the first deploy the owner sets blocking spending
  limits on Workers and on Durable Objects at $0.01 a month each (the smallest Cloudflare accepts;
  they count only use past the included amounts) and a $1 budget alert, since spending limits do
  not cover Containers. A Workers block stops every Worker on the account until the next billing
  period (static assets still serve); a Durable Objects block refuses new requests to every
  Durable Object.
- The daily awake budget is 45 minutes, closing to new shows at 40 (45 minutes plus the 70 s stop
  lag, 31 times, is 23.9 hours a month, inside the 25 hours the plan's included memory and CPU cover
  for one `basic` instance at full CPU). `basic` only: if it runs short, record it and ask the
  owner. Test shows count against it.
- The location hint is `apac` (D35); it cannot change without renaming the object.
- The rest is three steps, each one builder session that runs its own checks, with no separate
  review. M8b, M12, M13 and `native.yml` are dropped; the page and the README publish no load-test
  numbers.
- Deploys run in GitHub Actions on pushes to `main` that change what is deployed, after the tests;
  no `production` environment, no approval; `workflow_dispatch` stays for the owner. Sessions have
  no Cloudflare login: what needs the account runs in that workflow and prints notices.
- Commits use GitHub's noreply address. Agents do not change the git identity, rewrite history or
  edit `CLAUDE.md` unless the owner asks (they asked for the trim of 2026-12-10).
- The invented names (Pocket Thunder, Ninefold Hall, Pretend Bank, coins) stay unless the owner
  changes them when shown the first screens. The billing page is the owner's to read.

## Settled by the design

- Build and deploy from this Docker-less machine through GitHub Actions with
  `cloudflare/wrangler-action@v4`, not Workers Builds (D28).
- Cloudflare Containers: `durable_object` scheduling, one container whose Durable Object is made
  with a location hint, a `basic` instance, an idle stop decided from the engine's report, the daily
  budget, a 45-minute uptime drain, prices and worst cases at full CPU (D2 to D4, D22 to D24, D35,
  Section 10).
- Java 25, Spring Boot 4.2.0, the Maven Wrapper, PostgreSQL 18 inside the container, the native
  image, tests on real PostgreSQL without Docker here (D1, D5 to D11, D29).
- Payments: one `settle()` for the bank's answer, the retry, the callback and the reconciler; void
  tombstones; Pretend Bank on its own loopback port and pool (D13, D36, D37, 6.4).
- The game: `ARCHITECTURE.md` Section 15 and Appendix A (the copy deck).

## Step 2 (M8a + M9): the image and the first deploy

Progress file (local): `.tools/progress-step2.md`. Built, pushed and documented (Status). Open:

- Owner: the limits and the alert (above); a Cloudflare API token for this account only (Account >
  Workers Scripts > Edit, Account > Containers > Edit); the token and the account ID as the
  repository secrets `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID`. Until then Step 2 stops at
  "waiting for the secrets".
- The first deploy and M9's live checks, recorded here with dates:
  - the deploy run is green; `wrangler containers list` shows the app (other container apps on the
    account recorded: they share the included amounts); `wrangler containers images list` shows at
    most two engine images;
  - `check-live.mjs` passes: the portfolio in the CSP's `frame-ancestors`, `/api/v1/status` asleep,
    `403` for a `POST` from a foreign `Origin`;
  - `hostColo` lies in the hinted region (else rename the object's constant and deploy again);
  - the test show completes, with each wake's time (start to ready), `availableProcessors`, the GC,
    peak memory and CPU from the metrics, the instance type, the public URL, the address the engine
    saw for Durable Object traffic and the first-wake checks (PID 1, the PostgreSQL user,
    `/dev/shm`, the PostgreSQL settings);
  - nothing runs 7 minutes after the show's end with polling left open, and a wake with no show
    stops within 4 minutes;
  - no tester IP in the dashboard logs; the CPU time per invocation against `limits.cpu_ms` (100);
    other apps' Durable Object duration (all share 400,000 GB-s);
  - the next day, the billing page's Containers usage (the owner reads it).
- Rate-limit namespaces: one namespace's counters are shared by every Worker on the account that
  names it. None of the account's other apps whose configs are on this machine uses 7301 to 7303
  (checked 2026-12-10); a Worker deployed from elsewhere cannot be seen from here.

## Step 3 (M10 + M11): the game

The owner approves the invented names and the look from the first-screen screenshots (one copy
file holds the names).

Do: `game/` (Vite, TypeScript, Preact); self-hosted font subsets; the copy file from Appendix A;
the hall drawing (SVG); the first screen, waking, waiting room, doors open and the queue with Skip
(focus moves to the queue heading before Skip hides); the early-wake rule (portfolio referrer, or
the first tap or key press); polling once a second (seat states at once, movement replayed a second
behind); `away` when hidden and `leave` on `pagehide`, both `keepalive`; focus moves with
`preventScroll`; reduced motion; a cross-origin frame harness on port 5174 with the portfolio's
sandbox attributes. Then the map and seat grid; the suggested seat and its fallback; the hold sheet
with its timer and More time; paying, the staged and unstaged timeout copy, Try again and each
`settledBy`'s copy; `refunded` and `will_refund`; the ticket and result stub; the problem screens
(lost connection, ended while away, replaced, server full and restarting with automatic retry,
hourly and daily limits, closed for today, time limit, sold out, turn or hold ran out); the
recorded-show player, hidden until a recording exists; a screen-reader status region and page
titles; a short "How it works" panel (plain sentences and the proof numbers from the show's own
result) in place of M12's "For engineers" view.

First, settle M5's protocol gap: a poll sent before `away` but handled after it ends the pause,
since the engine takes every `GET /state` as the page coming back. Choose an explicit back signal
or a sequence number on polls that the away carries (an engine change, and the Worker's allowlist
if it adds a header).

Done when:

- screenshots at 390x844, 844x390 and 1440x900 of the first screen, waking and queue, in normal and
  reduced motion, inside the cross-origin frame, are checked by eye, and the first screen renders
  with the engine stopped;
- no console errors or CSP violations; no wake from the page opened on its own until a tap, and one
  wake 1 s after the first screen inside the harness (dev builds only);
- focus moves do not scroll the harness page; Tab reaches the main button and the panel's control,
  with the focus ring visible;
- the gzipped JS size, the tabular-figures check and the crowd-strip decision at 390 px are
  recorded (Section 15);
- a browser check plays the whole flow at 390x844 against `wrangler dev` plus the engine, by
  keyboard only and by pointer, to the ticket and the server's result lines; each problem screen is
  reached through dev settings or test hooks and screenshotted;
- the player plays a local fixture under the recording banner (none ships); hiding the page 90 s
  mid-hold finds the hold still yours with the same time left; a reduced-motion run has no animation;
- after 5 play-tests the feel numbers (360 waiting, 12 a second, 8 times) are tuned in
  `shared/show-settings.json` and recorded with the measured show lengths.

## Step 4 (M14 + M15): live and on the portfolio

M14, inside the daily budget: the game live with `check-live.mjs` passing; "usually wakes in about
N seconds" from the measured median, dated; a short capacity check from parallel GitHub jobs (one
show per address; `replaced` means two jobs shared one) gives the 95th-percentile hold time with N
shows at once, and sets the show cap and D15; `deploy.yml` with `record: true` records one live
show into `results/replays/<date>.json`, offered by the closed, full and failed-wake screens; on a
real phone, a screen locked mid-hold for under 2 minutes keeps the hold; a week later, the billing
page's Containers, Workers and Durable Objects usage compared with Section 10.

M15, in `../WebsiteShowcase` under its own `CLAUDE.md` (the owner approves the entry text and the
portfolio deploy, and tries the game on their phone): `integrations/seat-rush/meta.ts` and a static
`thumb.jpg`, under Integrations only (the showcase's cards load live previews and would wake the
engine); the portfolio's build and checks pass; in its viewer, at desktop size and 390x844, the game
plays to the ticket with no frame or CSP errors, and two reloads mid-show never give `server_full`;
every claim about Seat Rush outside this repository is backed by a result recorded here.

## Carried over from M1 to M7 (still open)

- Step 3 (M6): a lost `201` on a visitor's 10th show in an hour gives `429 visitor_hourly_limit` on
  the retry; limit screens take the newest answer's time ("free in 1 minute" may grow).
- Step 3 (M4): `/state` can say `paying` with `heldUntilMs` past while the open payment may still
  buy the seat (say it is being settled); a captured payment shows `paying` until the conductor's
  next look, and a hold asked for meanwhile answers `already_holding`: the ticket comes from `/state`.
- Step 3 (M3): a `202` with `reason: "bank_error"` needs its own words; `settledBy: "retry"` needs a
  line for `retryFoundCharge` true and one for false; a non-zero `chargesWithoutTicketOrRefund` too.
- Step 3 (M4): races and taken seats are often 0, and the estimate figures come from few buyers:
  the panel's numbers must read well at 0.
- `play.mjs` against a sleeping engine re-sends `POST /shows` every 2 s, and the Worker allows 5
  starts a minute, so a wake over about 8 s meets `429`; `live-run.mjs` wakes through `/status` first.
- M8b was dropped: the bank's connector keeps Tomcat's 200 threads, and requests run on Tomcat's
  platform threads, not virtual ones (Section 9). zonky 2.2.3 exists; the tests use 2.2.2.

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
- Durable show history in an outside database (Neon Free in Singapore; needs approval and a secret).
- Faster wakes with CRaC, if Cloudflare Containers ever supports checkpoint and restore.
- Deploy the image CI tested, by digest (`images.engine.image`), instead of rebuilding it.
