# Architecture

Seat Rush, designed 2026-12-03 from three research reports (Cloudflare Containers, the Java stack,
the game) and revised the same day after a design review. Sources are listed in Section 16. This
file says what is built, where it runs and why. `TASKS.md` says what is done and what is next.

Since 2026-12-10 the demo is static (D39): the game runs in the visitor's browser and the engine
runs only in CI, where its tests run and its native image plays a whole show. What this file says
about running the engine live on Cloudflare (the Worker, the Durable Object, waking and stopping
the container, the daily budget, the cost bounds, the deploy) describes the shelved design, kept
with its code in `worker/` for running it live again.

Sections 1 to 14 are for every session. Section 15 and Appendix A (the game screens and the copy
deck) are only needed for work on the game. The Review notes at the end record where this design
departs from its review, and why.

Words used here:

- **Show**: one visitor's game. One sale of 432 seats, with its own bots, queue and clock.
- **Buyer**: anyone in a show's queue. One is the visitor; the rest are bots.
- **Visitor**: the person playing. For limits only, a visitor is a daily-salted hash of their IP
  address (an IPv6 address by its /64).
- **Engine**: the Spring Boot app in the container.
- **Gate**: the part of the engine that lets buyers out of the queue to pick a seat.
- **Show time**: the show's own clock. It normally runs at wall-clock speed, and 8 times faster
  while the visitor fast-forwards. Every show has its own.
- **Settle**: finish a payment once the bank's outcome is known: sell the seat, or refund (6.4).

## 1. Summary

- The browser shows the game and decides nothing.
- A Cloudflare Worker serves the page, sets the headers, refuses bad and excess requests itself,
  and forwards the rest of `/api/v1/*` to one Durable Object.
- That Durable Object (`EngineHost`) wakes, watches and stops one Cloudflare Container, and passes
  requests to it. It keeps the daily awake-time budget and the per-visitor limits, and stops the
  container once the engine reports that no show has run for 5 minutes.
- The container runs the engine (Java 25 and Spring Boot 4.2, compiled ahead of time as a GraalVM
  native image) and PostgreSQL 18 side by side. Each wake starts with an empty database.
- The queue lives in the engine's memory. Seats, holds, payments and tickets live in PostgreSQL,
  where conditional updates and unique constraints enforce the guarantees. Every path that can
  finish a payment goes through one function, `settle()`, which locks the payment first.
- Pretend Bank is a fake bank inside the same engine, on its own loopback-only port, with its own
  schema and connection pool. The engine calls it over HTTP with a real timeout.
- Bots are virtual threads inside the engine that call the same booking code as the visitor.
- Images are built and deployed by GitHub Actions, never on this Windows machine.

## 2. Decision log

Each decision has its reason. Later sessions change a decision only by editing this table and
saying why.

| # | Decision | Reason |
|---|---|---|
| D1 | Java 25 LTS (Temurin 25.0.5.1+2), Spring Boot 4.2.0, Maven 3.10.2 via the Maven Wrapper (script-only). | 25 is the current LTS. JDK 27 is not LTS and has no GraalVM build. Boot 4.0's free support ends 31 Dec 2026. Maven 4 is still a release candidate, and `pom.xml` gives the `-Pnative` profiles for free. |
| D2 | One container at most: every `/api/v1` request goes to the Durable Object named by one constant, `"engine"`, through one function that also gives the location hint (D35). A unit test asserts the name never comes from request input. | Under the `durable_object` policy there is no `max_instances` and no spend limit for Containers. A fixed name is the only cap on how many containers run. One engine also means one source of truth. |
| D3 | `scheduling_policy: "durable_object"`, a plain `DurableObject` using `ctx.container`. No `@cloudflare/containers`. | The `default` policy and the `Container` class are deprecated (the class is maintained only to 31 Dec 2026). The policy cannot be changed later without a replacement app. |
| D4 | Instance `basic` (1/4 vCPU, 1 GiB, 4 GB disk). Each size has its own daily budget (Section 10). Since 2026-12-09 `basic` is the only size: nothing may be spent past the $5 plan, and a larger one would leave minutes a day (Section 10). If M9's measurements show it runs short, that is recorded and the owner decides; the fallbacks were `standard-1` (1/2 vCPU, 4 GiB, 8 GB) or a custom size, if `start()` accepts a cheaper one. | The smallest preset expected to fit a native engine plus PostgreSQL (to be measured). Past the included amounts, an awake hour costs about $0.010 with the CPU mostly idle and $0.028 at full CPU. |
| D5 | Deploy a GraalVM native image (Community edition: Serial GC, no JIT). Keep the JVM build for development and tests. Native-only failures first show when the container image is built, the step after M7 (changed 2026-12-09: the owner dropped the weekly `nativeTest` job planned for M7, to keep the project simple). If native blocks progress, ship the JVM build with an AOT cache and record why. The page says which one runs. As built in Step 2 (2026-12-09): the native image. Its smoke test found two native-only failures in its first CI runs, each fixed in the code (Section 9), and on the fourth run (2717a7e) it started in 0.28 s and played a whole show in the image. M8b, which was to measure both images under a 1/4-CPU, 1 GiB limit first, was dropped with the re-plan; the JVM image was not built, and the wake time and memory on `basic` come from M9's records. | On 2 vCPU, the best JVM start was 1.4 to 2.0 s and native was 0.13 s; JVM start slows sharply with less CPU. Native also needs about half the memory. Its costs (Serial GC, no JIT, slow builds) are stated, not hidden. |
| D6 | PostgreSQL 18 runs inside the same container, with `synchronous_commit=off`, and is thrown away when the container sleeps. The page says so. | No network hop, no secret, no outside free tier. PostgreSQL transactions, locks and constraints are what the guarantees should rest on, and what a reviewer expects to see. The disk is wiped on sleep anyway, so waiting for each commit to reach it would spend scarce CPU on nothing: the guarantees rest on isolation and constraints, not on surviving a crash. |
| D7 | Hybrid engine: the queue and gate in memory; seats, holds, payments and tickets in PostgreSQL. | Bot numbers then never drive database load, and every guarantee that matters rests on database rules that tests can attack. |
| D8 | Every guarantee in SQL uses explicit `JdbcClient` statements with Flyway migrations. No JPA. | Each guarantee is one visible statement that a reviewer can read. |
| D9 | A seat hold is one conditional `UPDATE` (free, or hold run out). A sale is one conditional `UPDATE` plus a ticket insert under `UNIQUE(show_id, seat_id)`, inside `settle()` (D36). | Under Read Committed, PostgreSQL re-checks the `WHERE` on the newest row, so two buyers cannot both win. The constraint is the last line of defence. |
| D10 | The show clock is passed into SQL as `:now` (milliseconds of that show's time). The SQL never calls `now()`. Every statement that uses `:now` also filters on `show_id = :showId`, and a test checks each one. | Fast-forward and tests both need a clock the engine controls. Two shows run at once with different clocks, so a statement without the show filter would act on the other show's rows at the wrong time. |
| D11 | Wording: "charged at most once, recorded exactly once". The page says "You're charged once". | Exactly-once delivery over a network is impossible. The single charge comes from idempotency keys. |
| D12 | `Idempotency-Key` header (IETF draft -09) required on every `POST` under `/api/v1/shows`, scoped to the buyer, stored with a request hash and the final response. A non-final answer (`202`, `5xx`) leaves the key free for a retry. | One rule for every action makes double taps and retries safe everywhere, not just at payment. |
| D13 | Pretend Bank runs in the engine on a second HTTP connector bound to `127.0.0.1:8090`, with its own schema and its own pool of 3 connections. The engine calls it with `RestClient` and a 4 s read timeout, never inside a database transaction. Its key is the engine's payment id, never the client's key. | The timeout path is then a real socket timeout. The operating system, not a check of the caller's address, keeps the bank out of reach from outside. With its own pool, engine work cannot starve the bank's handlers into real timeouts. The bank never trusts client input. |
| D14 | Polling, not a stream: the game asks `GET /state?since=` at the interval the server returns (`nextPollMs`, 1,000 ms while playing). Changes carry show-time stamps. Seat states apply as soon as an answer arrives; only movement is replayed about one second behind. | Short requests let the Durable Object go idle, make "the page went quiet" easy to detect and avoid unknowns about streaming through the container proxy. Once a second halves the requests of half-second polling and keeps the visitor's map about as fresh as the bots' snapshot (6.5). The server can slow clients down. |
| D15 | One show per visitor at a time (432 seats, 3,000 bots): a new show from the same visitor ends their previous one. At most 2 shows at once to start. M14's capacity check on the live instance sets the cap (M8b, which was to measure it in CI first, was dropped on 2026-12-09). | Each visitor gets a full sale. A reload or a second tab can't lock the visitor out with their own orphaned show, and one client can't take both slots. The cap protects a 1/4-vCPU instance until a measurement says more fit. |
| D16 | Bots are one virtual thread each, calling the booking services in-process. Their waits go through the show clock. | The bot code reads like a buyer's script, and 3,000 parked virtual threads are cheap. |
| D17 | Waiting room shuffled at doors open with the show's seed; first come, first served after that. The gate admits at most 12 buyers a second (show time), at most 40 choosing at once, and only while free seats (free, or held with the hold run out) outnumber buyers choosing. | The shuffle removes the reward for arriving first. The seat-aware gate means nobody is let in to an empty hall. |
| D18 | Wait estimate = people ahead / admissions per second over the last 10 s of show time. Until 2 s of history exist, the gate's set rate is used, and the page says so. When the rate is 0 there is no estimate, and the page says it can't estimate. Each buyer's first estimate and real wait are stored and published, with waits that overlapped a fast-forward reported apart. | It is the honest, checkable estimate. Publishing the error keeps it honest; reporting fast-forwarded waits apart keeps one skip from blurring the rest. |
| D19 | Holds and turns last 2:00 of show time, extendable by 2:00 up to 10 times, with a warning at 0:30. While the visitor's page is hidden, their own turn and hold pause, for up to 3 minutes in all per show. | WCAG 2.2.1 Timing Adjustable, through its Extend option: a warning more than 20 s ahead, one simple action to extend, at least 10 extensions. The pause means answering a message doesn't cost the seat. Bots get the same lengths. |
| D20 | A payment whose hold was lost is refunded: at once by the request that finds out, otherwise by the reconciler. Holds are never extended automatically. | One simple rule for late money. Holds stay a fixed, visible promise. |
| D21 | A show's bots stop at sell-out or 3:00 of wall time after doors open. A show ends when the visitor has finished, when the same visitor starts another show, 60 s after the visitor's last poll (or, if the page said it was hidden, once the visitor's 3 minutes of pause per show run out), or 30 min after it was created, whichever comes first. | It bounds the container's work per show while letting a visitor with extensions, or an interruption, finish. |
| D22 | The game asks for an early wake (`POST /api/v1/wake`) only when the portfolio frames it (1 s after the first screen is visible) or on the visitor's first tap or key press; Join always wakes. A wake that starts no show is stopped 2 minutes after it is ready, and after 20 such wakes in a UTC day only Join wakes. Static pages, `GET` requests and status checks never wake the engine. | Visitors arriving from the portfolio read the first screen for a few seconds, which hides most of the cold start. Crawlers and link previews rarely tap or arrive framed by the portfolio, and the cap bounds what stray wakes can cost: about 45 minutes of the day's budget at most. Since the budget became 45 minutes (D24, 2026-12-09), 20 show-less wakes of about 2 minutes each use the 40 minutes that close the box office, so the budget, not the cap, ends a day of stray wakes, and the cap is reached only with shorter wakes (failed or exited ones). The cap is kept as it is. |
| D23 | The engine decides idleness. The Durable Object's alarm reads the engine's report on the management port and stops the container 5 min after the last show ended (2 min after a wake that started no show). Requests for `/status` and `/engine/stats` never keep it awake. Whatever the report says, the container is also stopped after 10 min with no request for a show. `setInactivityTimeout(5 min)` stays on as the last layer. | Only the engine knows whether a show is running. An open engineer view, or a client polling an ended show, must not keep the container awake, and the platform timeout restarts with every request the Durable Object handles. The 10-minute rule catches an engine that wrongly reports a show. |
| D24 | Daily awake budget of 45 minutes per UTC day, kept as awake intervals in the Durable Object's SQLite and checked on every request and every alarm. From 40 minutes, no new wakes or shows; at 45 minutes the container is stopped, whatever is running. (Changed 2026-12-09, in the re-plan after M7: it was about 3 h, closing at 2 h 50 min; the review notes of M6 cite those values.) | The owner asked for nothing to be spent past the $5 plan. 45 minutes and the 70 s stop lag, 31 times, are 85,870 s, 23.9 hours a month: inside the 25 GiB-hours of memory and 375 vCPU-minutes that the plan includes, which one `basic` instance uses up in 25 hours even at full CPU (Section 10). The 3 h budget allowed about $1.90 a month past the plan. Working it out from stored intervals keeps it in force if the alarm stops. Since the budget is no longer than the 45-minute uptime limit, that limit's drain now comes only for a wake that crosses 00:00 UTC. |
| D25 | Visitor limits keyed by a hash of the IP (IPv6 by its /64) with a daily salt that the Durable Object generates and the Worker caches for the day: 10 shows an hour and 30 minutes of shows a day per visitor; Rate Limiting binding for bursts. No cookies. | Third-party cookies are blocked in iframes (Safari). The daily salt means raw IPs are never stored and hashes cannot be linked across days. An IPv6 client controls a whole /64. The daily allowance stops one client keeping a slot, or the budget, busy all day. |
| D26 | The API is same-origin only: no CORS headers, `POST`s must carry the Worker's own `Origin`. | Only the game should drive shows. |
| D27 | Security headers come from `game/public/_headers` (Workers static assets). `frame-ancestors 'self' https://portfolio.doctorwilddoctorwild.workers.dev`. | Static responses stay free of Worker invocations, and the same pattern already serves another demo inside the portfolio's frame. |
| D28 | Deploy from GitHub Actions: `.github/workflows/deploy.yml`, with `cloudflare/wrangler-action` v4.1.3 pinned by commit SHA and wrangler 4.171.0. CI calls it on a push to `main` that changes what is deployed, after the engine, Worker and image jobs pass; the owner can also run it by hand. The credentials are the repository secrets `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID`; while either is missing, the workflow says so in a notice and passes. No approval step and no `production` environment (changed 2026-12-09, in the re-plan after M7). No Workers Builds, no deploys from this machine. | The runner has Docker 28 and Java 25; this machine has neither Docker nor WSL. Workers Builds has an open Docker bug and no Java. The owner dropped the approval when Seat Rush's own deploys stopped needing their OK (`CLAUDE.md`), so a session deploys with `git push` alone; the tests passing first, the spending limits and the daily budget are the guards. Sessions have no Cloudflare login, so what the account shows (deploy output, container and image lists) comes out of the workflow as notices. |
| D29 | Tests: JUnit 6 against real PostgreSQL 18, through zonky embedded-postgres here and Testcontainers in CI. Property tests are seeded randomized JUnit tests that log the seed. No jqwik. | Real PostgreSQL locking is what the guarantees rest on. jqwik targets JUnit Platform 1.x and its author discourages use with AI agents. |
| D30 | Error bodies are RFC 9457 problem details (`application/problem+json`) with a stable `code`. | Spring 7 supports it out of the box, and clients switch on `code`, not on prose. |
| D31 | The game is Vite + TypeScript + Preact, self-hosted fonts, no third-party requests. | A few small screens; a tiny bundle loads fast on a phone in an iframe; JSX is familiar from the portfolio. |
| D32 | Show settings (seats, bots, price, timings, caps) live in one file, `shared/show-settings.json`, read by the engine and the page. | The first screen's numbers stay true while the server sleeps. |
| D33 | Load test results are written by the workflow that ran them and committed by that workflow, with the run URL. The README table and the page are generated from that JSON. | No person touches a number between the run and the page. |
| D34 | No load test against the live deployment unless the owner approves it. | That use is billed. |
| D35 | The Durable Object is created with a location hint, `get(idFromName("engine"), { locationHint })`: `apac` unless the owner picks another region in M9. It is the same function as D2, and nothing calls the object before the first deploy. | An object stays where it was first created, near its first caller, and only the first `get()` honours a hint. Without one, the first caller would be the US runner of the first deploy, and visitors elsewhere would cross an ocean twice on every request. |
| D36 | All four paths that can finish a payment (the bank's answer, the visitor's retry, the bank's callback, the reconciler) call one `settle()`, which locks the payment row first and changes nothing if the payment is already settled. Bank voids are tombstones. | Without one gate, a slower path can take the refund branch for a payment a faster path already turned into a ticket, or a charge can land after a void. |
| D37 | Three ports in the container: `8080` serves only `/api/v1/**`; `8081` is the management port (health, and the engine report the Durable Object reads); Pretend Bank and its callback route are on `127.0.0.1:8090`. | Cloudflare does not document which address the container sees for Durable Object traffic, so nothing may depend on it. A loopback bind is enforced by the operating system, and each port serves only its own routes. |
| D38 | Workers invocation logs are off. The Worker forwards an allowlist of headers, never IP or location data. | Invocation logs record request headers, including the visitor's IP, and keep them for 7 days. The page promises that IPs are used only as a salted hash. |
| D39 | The demo is static (the owner, 2026-12-10). The game runs in the visitor's browser with a small model of the engine's rules and the numbers of `shared/show-settings.json`, and is hosted as plain files. The engine does not run live: CI runs its tests and plays a whole show in its native image on every push, and the game's "How it works" panel shows that show's numbers with their date and run, saying plainly what runs where. The live hosting (D2 to D4, D22 to D28, D35; Sections 4, 9's "Waking and stopping", 10 and 13's deploy) is shelved with its code in `worker/`; CI no longer calls `deploy.yml`. | It is a portfolio demo. A live engine needed the owner's API token, two secrets and spending limits, made visitors wait for a wake, and, inside the free amounts, allowed only about five or six separate visits a day before closing (estimated from D23's 5-minute idle stop and D24's 40 minutes, not measured). A static game opens at once, is never closed, costs nothing, and the engine's guarantees are still shown by real runs. |

## 3. Components and what runs where

| Component | Runs on | Does | Never does |
|---|---|---|---|
| Game (`game/`) | The visitor's browser | Draws screens and animation from what the server says. Generates idempotency keys. Polls while visible, and tells the server when it is hidden or closed. | Decide who gets a seat, compute a published number, store anything, set cookies. |
| Worker (`worker/src/index.ts`) | Cloudflare Workers | Serves the static game (with `_headers`). Checks method, path, size and `Origin` on `/api/v1/*` and answers every refusal itself. Hashes the IP (IPv6 by its /64) with the day's salt, fetched once per isolate from the Durable Object. Applies rate limits. Forwards allowlisted headers only. | Wake the engine for a `GET`, hold game state, log or forward IPs. |
| Durable Object `EngineHost` (`worker/src/engine-host.ts`) | Cloudflare Durable Objects, one instance, placed by a location hint | Starts, probes, proxies to and stops the container, deciding when from the engine's report. Keeps in its SQLite: awake intervals and the daily budget, wake times, show-less wakes, the daily salt, per-visitor show counts and show time. Answers `GET /api/v1/status` and `GET /api/v1/engine/stats` itself. | Run game logic. |
| Engine (`engine/`) | Cloudflare Container, image `engine` | Shows, queue, gate, show clocks, bots, holds, payments, reconciler, end-of-show check, stats. Java 25, Spring Boot 4.2, native image. API on port 8080, management on 8081. | Reach the internet (`enableInternet: false`). |
| PostgreSQL 18 | Same container, `127.0.0.1:5432` | Seats, holds, payments, tickets, refunds, idempotency records, bank ledger, wait log, show results. | Survive a sleep. Each wake starts empty. |
| Pretend Bank | Inside the engine, `127.0.0.1:8090`, own schema and pool | Takes charges by key, answers late when told to, sends callbacks, answers status queries, refunds, voids. | Accept a connection from outside the container. |
| Load generator (`loadtest/`) | GitHub Actions runner | Plays many HTTP buyers against the engine image on the same runner, with the engine held to the live size. Writes JSON. | Run against the live site without the owner's approval. |
| CI and deploy (`.github/workflows/`) | GitHub Actions | Tests, builds the image, measures start-up, deploys after approval. | Deploy without the owner's approval. |

### How the page says so

- The "For engineers" view has a "What runs where" list with the rows above in plain words, the
  Durable Object included (copy in Appendix A).
- The engineer view's opening says every decision is made by the Java server and every number
  about your show comes from it. Settings (432 seats, 3,000 bots) come from the settings file; the
  wake time comes from the Durable Object; the load test from a committed JSON file. Each number
  in that view is labelled with where it came from.
- The page names the database, says it is thrown away when the server sleeps, and says it does not
  wait for writes to reach the disk.
- It says that Pretend Bank is a fake bank inside the same server, reached over HTTP.
- It says the bots skip the internet path that the visitor's clicks take.
- It says the first payment's timeout is staged, and says so when a timeout was not.
- It says the server is Java compiled ahead of time with GraalVM (or the JVM, if D5 falls back).
- It never claims a location. The Durable Object and the container may run in different places.

## 4. Request flow

### Page load

1. Browser `GET /`. The Worker's static assets answer with `index.html`, the bundle and the
   fonts. `_headers` adds the CSP and the other headers. No Worker code runs, nothing wakes.
2. The game draws the first screen from `shared/show-settings.json` (bundled). It is complete
   with the engine asleep.
3. The game calls `GET /api/v1/status` once. The Durable Object answers from its own state: the
   engine asleep, waking, ready or restarting; whether the box office is open; the typical wake
   time and the budget. No wake.
4. The game asks for an early wake (`POST /api/v1/wake`, D22) when the portfolio frames it
   (`document.referrer` or `location.ancestorOrigins` names the portfolio origin) and the first
   screen has been visible for 1 s, or on the visitor's first tap or key press. It skips this when
   `navigator.webdriver` is true. Join always wakes.

### Wake

1. The Worker checks `Origin`, the rate limits and the body size, answering any refusal itself,
   then forwards to the stub that `engineStub(env)` makes:
   `env.ENGINE.get(env.ENGINE.idFromName("engine"), { locationHint: "apac" })` (D2, D35).
2. The Durable Object re-arms its alarm if the container is running and `getAlarm()` returns
   null, and works out today's awake time from its stored intervals (D24). From 40 minutes it
   answers `503 closed_for_today`. For `POST /wake` it also counts today's show-less wakes; after
   20 it answers `200 { engine: "asleep", prewake: false }` and does not wake (D22).
3. If `ctx.container.running` is false, it calls `ctx.container.start({ image:
   ctx.container.images.engine, instance: "basic", enableInternet: false, env })`, opens an awake
   interval in SQLite, calls `ctx.container.setInactivityTimeout(300_000)`, starts
   `ctx.container.monitor()` and sets an alarm. It answers `202 { engine: "waking" }` at once.
4. Readiness is probed on the management port,
   `ctx.container.getTcpPort(8081).fetch("http://engine/actuator/health/readiness")` (D37), on
   every status request while waking and by an alarm every 2 s. `start()` returns before the app
   is ready, so `running` alone is not trusted. A wake that is not ready after 90 s is stopped and
   logged as failed.
5. The first `200` marks the engine ready and stores the wake duration (start call to first
   ready answer).
6. In the container, `tini` runs `entrypoint.sh`, which starts PostgreSQL as the `postgres` user
   (`pg_ctl -w`, data directory made at image build), then the engine. Flyway migrates the empty
   schema at start-up. Readiness turns UP on `ApplicationReadyEvent`.

### A show

1. The visitor taps Join. `POST /api/v1/shows` with a fresh `Idempotency-Key`.
2. Worker: checks, rate limit (show creation has its own, tighter limit), sets `X-Visitor` (the
   salted hash) and builds the forwarded request from the header allowlist (Section 11). Forwards
   to the Durable Object.
3. Durable Object: checks the budget, the visitor's shows this hour and show time today, and
   whether it is draining (Section 9). If the engine is not ready, it starts the wake and answers
   `503 engine_waking` with `Retry-After`. The game then shows the waking screen, polls `/status`
   each second and re-sends the same request (same key) when ready.
4. When ready, the Durable Object adds `X-Engine-Api: 1`, notes the time (the 10-minute rule of
   D23 counts only show requests) and proxies with `getTcpPort(8080).fetch(request)`. It counts
   the show against the visitor when the engine answers `201`, reading the show id from the
   answer, once per show: a replay (`Idempotency-Replayed`) counts a show whose first answer was
   lost, and a show counted already is not counted again. Changed after M6's third review: a replay
   was never counted, so a show whose `201` was lost was missing from the visitor's hour. Until the
   object knows whether a request whose answer was lost made a show, that request counts as one
   (Section 9, Joins whose answer was lost).
5. Engine: ends the visitor's running show, if there is one (`replaced`, D15), checks the show
   cap, creates the show (seats rows, bots, seed), and answers with the show id, a buyer token and
   the first state.
6. The game polls `GET /api/v1/shows/{id}/state?since={cursor}` with `Authorization: Bearer
   {buyerToken}` at the interval each answer gives (`nextPollMs`). When the page is hidden it
   sends `POST /away` (with `keepalive`) and stops polling; the first poll after it is visible
   again resumes the visitor's timers. On `pagehide` it sends `POST /leave` with `keepalive`.
7. Actions (skip, hold, extend, release, pay) are `POST`s with an `Idempotency-Key`. A retry of the
   same action reuses its key.
8. The game stops polling on `404`, on `410`, and once the state carries `result`.

### Payment with the staged timeout

1. Pay: `POST /payments` with key K. The engine claims the idempotency record, inserts a
   `PENDING` payment and commits. Then, outside any transaction, it calls Pretend Bank
   `POST /bank/charges` (key = payment id) with a 4 s read timeout. For the visitor's first
   attempt in a show it adds the staging header `X-Pretend-Bank-Scenario: answer-late`.
2. Pretend Bank commits the charge, then waits 6 s before answering. Its callbacks for that charge
   are due 10 s after the late answer (16 s after the charge). The engine's read times out at
   4 s. The engine moves the payment `PENDING -> UNKNOWN`, marks K retryable, and answers
   `202 { status: "unknown", reason: "bank_timeout", staged: true }`. The seat stays held.
3. Try again: the same request with K. The engine finds the payment `UNKNOWN`, asks the bank again
   with the same bank key, and the bank returns the existing charge with `replayed: true`.
   `settle(payment, charge, "retry")` sells the seat and issues the ticket in one transaction. The
   answer is `201` with the ticket, `chargeCount: 1`, `recoveredFromTimeout: true`,
   `settledBy: "retry"` and `retryFoundCharge: true` (Section 5).
4. The callback arrives about 10 s later. `settle()` finds the payment `CAPTURED` and changes
   nothing; its second copy is dropped by the event table. So duplicate delivery happens in every
   show the visitor pays in.
5. Other orders end the same way, each with its own words on the page (Appendix A). A visitor who
   waits more than about 12 s before trying again finds the payment already settled by the
   callback (`settledBy: "callback"`), and Try again returns that ticket. A visitor who never
   retries sees the ticket arrive in the state. If the hold was lost by then, the charge is
   refunded. 6.4 lists every order and its test.

## 5. API contract (v1)

All under `/api/v1`, JSON in and out, same-origin only. Times are integers: `...AtMs` and `...Ms`
are in show time, except `...WallMs` (wall-clock durations) and `serverTimeMs` (Unix ms). Seat ids
are 1 to 432 (row A seat 1 is 1).

### Endpoints

| Method and path | Answered by | Auth | Wakes engine | Success |
|---|---|---|---|---|
| `GET /status` | Durable Object | none | no | `200` engine state, box office, typical wake, budget |
| `POST /wake` | Durable Object | none | yes, unless today's show-less wakes are used | `202` waking, `200` ready, or `200 { prewake: false }` |
| `POST /shows` | engine | none | yes (answers `503 engine_waking`) | `201` show, buyer token, first state |
| `GET /shows/{showId}/state?since={cursor}` | engine | buyer | no | `200` state since cursor |
| `POST /shows/{showId}/skip` | engine | buyer | no | `200 { speed: 8 }` |
| `POST /shows/{showId}/turn/extend` | engine | buyer | no | `200 { turnEndsAtMs, extensionsLeft }` |
| `POST /shows/{showId}/holds` `{ seatId, fallback? }` | engine | buyer | no | `201 { holdId, seatId, heldUntilMs, extensionsLeft, fellBack }` |
| `POST /shows/{showId}/holds/{holdId}/extend` | engine | buyer | no | `200 { heldUntilMs, extensionsLeft }` |
| `POST /shows/{showId}/holds/{holdId}/release` | engine | buyer | no | `200` |
| `POST /shows/{showId}/payments` `{ holdId, amountCoins }` | engine | buyer | no | `201` captured with ticket, or `202` unknown |
| `GET /shows/{showId}/payments/{paymentId}` | engine | buyer | no | `200` payment status |
| `POST /shows/{showId}/away` | engine | buyer | no | `200 { pauseLeftWallMs }` (pauses the visitor's turn and hold) |
| `POST /shows/{showId}/leave` | engine | buyer | no | `200` (ends the show early) |
| `GET /engine/stats` | Durable Object, from its copy of the engine report | none | no (`503 engine_asleep`) | `200` stats since the server woke, with `ageMs` |

While the engine is asleep, show routes get `404 show_not_found` from the Durable Object without
waking it, or `503 closed_for_today` after a budget stop.

"Buyer" auth is `Authorization: Bearer {buyerToken}`. The token is `{buyerId}.{mac}`, where `mac`
is the HMAC-SHA256 of the buyer id under a key the engine generates at each start and keeps only
in memory. The engine stores no token and no hash of one: it recomputes the mac to check a token,
and to rebuild the token when it replays a stored `POST /shows` answer (stored without it). Routes
outside this table get `404` from the Worker and never reach the engine, and on port 8080 the
engine itself serves nothing but `/api/v1/**` (D37).

`fallback: "next_best"` is sent only by the suggested-seat button (6.3).

Load-test routes, only with the `loadtest` profile (Section 12): `POST /test/crowds` creates a
crowd show (N seats, no bots, slow polling) and `POST /test/crowds/{showId}/buyers` adds an HTTP
buyer and returns its token. The deployed engine starts without that profile, the Worker never
routes `/test`, and a contract test checks both routes answer `404` without it.

### Main payloads

`POST /shows` answers:

```json
{ "showId": "uuid", "buyerId": "uuid", "buyerToken": "buyerId.mac", "seed": 81273,
  "settingsVersion": 1, "state": { "...": "same shape as GET /state" } }
```

`GET /state` answers (arrays are `[showTimeMs, ...]` to keep polls small):

```json
{ "cursor": 1842, "serverTimeMs": 1764750000000, "showTimeMs": 23500, "speed": 1,
  "phase": "doors | queue | turn | held | paying | done | ended", "nextPollMs": 1000,
  "you": { "place": 184, "ahead": 183, "estimateMs": 15000, "estimateBasis": "measured",
           "firstEstimateMs": 15000, "turnEndsAtMs": null, "turnExtensionsLeft": 10,
           "paused": false, "hold": null, "payment": null, "ticket": null,
           "botAttemptsOnYourSeat": 0, "likelySoldOutBeforeYou": false },
  "queue": { "waiting": 2599, "behind": 2416, "choosing": 31, "gateRatePerSec": 11.6,
             "admitted": [[23400, 3]] },
  "seats": { "free": 212, "held": 17, "sold": 203, "changes": [[23410, 57, "held"]] },
  "counters": { "triedTakenSeats": 4212, "races": 37, "botAttemptsOnHeldSeats": 612,
                "paymentsRetried": 214, "secondTicketsRefused": 0 },
  "result": null }
```

`estimateBasis` is `measured`, `gate_rate` (less than 2 s of history) or `none` (the rate is 0,
and `estimateMs` is null). Once the visitor has paid, `you.payment` is `{ paymentId, status,
staged, settledBy, retryFoundCharge, refund }` (`retryFoundCharge` added after M3's second review,
so the page's words for a retry survive a reload).

`result`, once the end-of-show check has run:

```json
{ "endReason": "sold_out | time_cap | visitor_left | replaced | quiet | error",
  "seats": 432, "sold": 432, "durationWallMs": 46000, "durationShowMs": 61000,
  "secondTicketsRefused": 0, "seatLedgerMismatches": 0,
  "chargedTwice": 0, "chargesWithoutTicketOrRefund": 0, "ticketsWithoutOneCharge": 0,
  "refunds": 0, "triedTakenSeats": 4212, "races": 37, "paymentsRetried": 214,
  "outOfOrderAdmissions": 0,
  "yourWait": { "estimateMs": 15000, "actualMs": 17100, "skipped": false },
  "estimateError": { "buyers": 2950, "medianAbsMs": 1800, "p90AbsMs": 4000,
                     "fastForwarded": { "buyers": 51, "medianAbsMs": 6100, "p90AbsMs": 9800 },
                     "noEstimate": 0 },
  "checkComplete": true }
```

As built in M4 (`ShowCheck`; the HTTP answer is M5's): the numbers above are an example, and a real
show's are in `TASKS.md` ("Verified in M4"). `endReason: "error"` was added in M4 (V6 widens the
`CHECK` on `shows.end_reason`): a show whose conductor failed ends with it, for Appendix A's "The
ticket server hit a problem and stopped this show." `yourWait` is null if the visitor was never
admitted; `estimateError`'s errors cover admitted buyers only (an error needs a real wait), and
`noEstimate` counts every buyer who joined the queue without an estimate (first estimate `none`),
admitted or not, as 6.2 says. (Changed after M4's review: it counted admitted buyers only, so the
rate-0 show of `TASKS.md`, whose 19 such bots were never admitted, reported 0.) `paymentsRetried`
counts payments, each once, that a pay request retried: the key of an earlier request, or another
key for a hold whose payment exists (a replay of a stored answer is not a retry).
`outOfOrderAdmissions` has two parts since M4 (6.6).

`POST /payments` answers `201`:

```json
{ "paymentId": "uuid", "status": "captured", "chargeCount": 1, "recoveredFromTimeout": true,
  "settledBy": "retry", "retryFoundCharge": true,
  "ticket": { "ticketId": "7Q4-F12", "seatId": 132, "row": "F", "number": 12,
              "block": "Front centre", "boughtAtServerMs": 1764750000000 } }
```

or `202`: `{ "paymentId": "uuid", "status": "unknown", "reason": "bank_timeout", "staged": true,
"heldUntilMs": 141000 }`.

- `settledBy` is `answer`, `retry`, `callback` or `reconciler`: which path settled the payment.
- `retryFoundCharge`, for `settledBy: "retry"` only (null for the other paths): true when the
  retry's bank call found the charge an earlier try had made (Pretend Bank answered
  `replayed: true`), false when no earlier try had charged the key, so the retry's own call made
  the charge (a first call that never reached the bank). It is stored with the payment when the
  retry captures it, so every answer about the payment says the same. Added after M3's second
  review: the `201` did not say which, and Appendix A's line for a retry says it found the charge.
- `staged` is true only when this attempt carried the scenario header and its read timed out, the
  one way the staged late answer ends. A real timeout says false, and so does a staged attempt that
  failed otherwise (a dropped connection, a connect timeout, a server error: `reason: bank_error`).
  (Changed after M3's review: a staged attempt that never reached the bank said `staged: true`.)
- `chargeCount` is Pretend Bank's count of this buyer's charges in this show, less refunds, read
  from the bank after the sale. It is not a constant: a double charge would show here. (M3: it is
  `null` if that read fails; the payment is captured all the same.)
- `recoveredFromTimeout` is true when a pay request's bank call for the payment timed out or failed
  before the payment was captured, whichever path then settled it (M3: the payment's `timed_out`
  flag, set only by the move to `UNKNOWN`). It is fixed when the payment is captured, so every
  answer about a payment says the same: a call that times out after another path captured the
  payment changes nothing. (Changed after M3's review: such a call set the flag, so a second key
  that captured the payment while the first key's staged call waited answered, and stored, `false`,
  and the first key, after its timeout, `true`.)
- The `202`'s `reason` is `bank_timeout` when the engine's read timed out, `bank_error` when the
  bank could not be reached or answered with a server error (added in M3: a connection that drops
  is not a timeout, and the page should not say the bank was slow).

### Errors

Every error is RFC 9457 problem details, `Content-Type: application/problem+json`:

```json
{ "type": "/api/v1/problems/seat_taken", "title": "Seat taken", "status": 409,
  "detail": "Another buyer holds or bought this seat.", "code": "seat_taken",
  "nextBest": 134 }
```

`429` and `503` also send `Retry-After` and `retryAfterSeconds`. The game switches on `code` only.

| Code | Status | When |
|---|---|---|
| `invalid_request` | 400 | Bad JSON, wrong types, body over 2 KB, unknown seat |
| `idempotency_key_missing` | 400 | A `POST` under `/shows` without the header |
| `unauthorized` | 401 | Missing or wrong buyer token |
| `forbidden_origin` | 403 | `POST` with a foreign or missing `Origin` (Worker) |
| `show_not_found` | 404 | Unknown show, or the engine slept since |
| `not_in_queue`, `not_your_turn` | 409 | Action not allowed in this phase |
| `seat_taken` | 409 | The hold lost the race (no `fallback` asked, or no free seat left for it); carries `nextBest` |
| `already_holding` | 409 | The buyer already holds a seat, or has a ticket (since M4's second review, 6.3) |
| `sold_out` | 409 | No free seats |
| `hold_expired` | 409 | Pay or extend after the hold ran out; carries `refund.status` (`refunded` or `will_refund`) if a charge was made |
| `payment_in_progress` | 409 | Release while a payment is `PENDING` or `UNKNOWN` |
| `payment_refunded` | 409 | Pay: the database refused the ticket (layer 2: the seat or the buyer already has one from another payment), so the charge is refunded; carries `refund.status`. Added in M3; it should never be seen. A refusal for the seat counts in `secondTicketsRefused`, which should stay 0; one for the buyer does not, but since M4's second review a buyer who has a ticket gets no hold (`already_holding`), so the API cannot reach it (M3's third review found the row said only the first) |
| `no_extensions_left` | 409 | The 11th extension |
| `request_in_progress` | 409 | The same key is still being processed; retry after 1 s |
| `show_ended` | 410 | The show has ended; carries `endReason` |
| `idempotency_key_reused` | 422 | Same key, different request |
| `amount_mismatch` | 422 | `amountCoins` differs from the price |
| `rate_limited` | 429 | Worker rate limit |
| `visitor_hourly_limit` | 429 | 10 shows in the last hour for this visitor |
| `visitor_daily_limit` | 429 | 30 minutes of shows today for this visitor; carries `reopensAt` |
| `engine_asleep` | 503 | `/engine/stats` while asleep (never wakes it) |
| `engine_waking` | 503 | `POST /shows` while waking; retry with the same key |
| `engine_restarting` | 503 | The engine is draining before a restart: a new image, another API version or the uptime cap (Section 9) |
| `server_full` | 503 | Show cap reached; carries `running`, `max`, `retryAfterSeconds` |
| `closed_for_today` | 503 | Daily awake budget used; carries `reopensAt` (UTC ISO time) |
| `internal_error` | 500 | Anything else; carries an `errorId` that is also logged |

### Idempotency keys

- Header `Idempotency-Key`, a UUID made by the game (`crypto.randomUUID()`) per action. A retry of
  the same action sends the same key; a new action gets a new key.
- Required on every `POST` under `/shows`. `POST /wake` needs none; it is idempotent by nature.
- Scope: the buyer for show actions; the visitor hash for `POST /shows`. Stored in
  `idempotency_records` with the method and path, the SHA-256 of the body, a state
  (`in_progress`, `retryable` or `done`), `claimed_until`, the resource it made (for example the
  payment id) and, once `done`, the response status and body. Primary key `(scope, key)`.
- A request claims its key: it inserts the row as `in_progress` with `claimed_until` 15 s ahead,
  or takes over a `retryable` row, or an `in_progress` row past `claimed_until`, with the same
  request hash.
- Same key and same request, `done`: the stored response is replayed, with
  `Idempotency-Replayed: true`. Same key, different request: `422 idempotency_key_reused`. Same
  key `in_progress` and still claimed: `409 request_in_progress`.
- Final answers (`200`, `201` and the engine's own `4xx`) set the row `done` with the response.
  Every other answer (a `202 unknown` payment, any `5xx`) sets it `retryable`, so the next try with
  the same key resumes the work (6.4) instead of meeting `409 request_in_progress`.
- A stored `POST /shows` answer is kept without its buyer token, which is rebuilt on replay.
- Records live as long as the database: until the container sleeps.
- Built in M3 (`IdempotencyStore`), with two additions. A claim carries a random token
  (`claim_token`), and only the holder of the token can finish the row (store the answer, mark it
  retryable, record the resource): a request that outlives its 15 s claim, which another request
  with the key then takes over, cannot overwrite the new owner's answer (a test covers it). And the
  request hash is the SHA-256 of the method and path and the request's fields as sorted JSON, not
  of the raw body; M5 decides whether to hash the raw bytes. A claim is single statements, each its
  own transaction; the `202` path marks the key retryable in the same transaction that moves the
  payment to `UNKNOWN`, so a retry sent the moment the `202` arrives never meets
  `409 request_in_progress` (a broken copy without that line failed the test, TASKS.md).
- Built for every `POST` under `/shows` in M5: `ActionKeys` claims the key of a skip, an extension
  of the turn or the hold, a hold, a release, `away` and `leave`, in the buyer's scope; the pay
  request keeps its own claim inside `PaymentService`, which resumes its work on a retry; `POST
  /shows` claims in the visitor's scope (`visitor:{X-Visitor}`). Decided in M5: the hash stays the
  request's fields as sorted JSON, not the raw bytes. A client that sends the same fields in another
  order or spacing is retrying the same action, and a `422` for it would only confuse; and since
  every route refuses a field it does not take (`invalid_request`), two requests that hash the same
  cannot differ in anything the engine reads. A route's own `4xx` found after the claim (an unknown
  seat, say) is stored with the key like any final answer.

### Versioning

The path carries the major version. The Durable Object adds `X-Engine-Api: 1`. An engine that
speaks another version answers `503 engine_restarting`, and the Durable Object drains and restarts
the container on the current image (Section 9).

### As built in M5 (`dev.seatrush.engine.api`)

The contract tests (`ApiContractTests`, `ShowLimitsTests`, `CrowdRoutesTests`, Section 12) and a
whole show played over HTTP by `scripts/play.mjs` are in `TASKS.md` ("Verified in M5").

- Order of the checks. `X-Engine-Api` first, in a filter (`ApiGuardFilter`): a request that names
  another version, or none, answers `503 engine_restarting` with `Retry-After: 10`. Then, on a show
  route, the show (`404 show_not_found` for an unknown or malformed id, and after a restart, whose
  new key no old token passes), the token (`401 unauthorized` if it is missing, wrong, or another
  show's buyer's), the idempotency key and the body (`400`), and last the show's step. The key
  decides before the show's step even once the show is over, ending or ended (D12): a key that has
  an answer replays it, and a pay key that a `202` left retryable resumes its payment; only a new
  key meets the over show (below). (Changed after M5's review, which found every `POST` to an ended
  show answering `410`, a stored answer and "Try again" included.) `X-Visitor` (8 to 128 characters
  of `[A-Za-z0-9_-]`) is required on `POST /shows` only; it is the idempotency scope there and the
  visitor of the one-show rule.
- Bodies: at most 2,048 bytes (by `Content-Length`, then by reading at most one byte more); a JSON
  object with no field the route does not take; an empty body is `{}`. Ids in paths and bodies must
  be canonical UUIDs.
- Answers the table left open: `release` answers `200 { seatId }`; `leave`
  `200 { endReason: "visitor_left" }`; `GET /payments/{id}` `200 { paymentId, status, staged,
  settledBy, retryFoundCharge, recoveredFromTimeout, refund, ticket }`, and `400 invalid_request` for
  a payment that is not this buyer's in this show (an unknown id, like an unknown seat; no new code);
  `server_full` carries `retryAfterSeconds: 10`. Paths under `/api/v1` that the engine does not have
  answer `404` as problem details without a `code` (the Worker answers them first in production).
- `/state`. The `cursor` counts one stream per show that holds both the seat changes and the
  admissions (`SeatChanges`, one counter), so one number covers both; a poll gets what came after its
  `since` up to the newest cursor, read together, so the next poll from that cursor misses nothing and
  repeats nothing. An admission enters the stream with the turn it gives, under the show's lock, and
  the state reads the buyer's view before the stream, so a state that shows the turn shows the
  admission (found in M5: read the other way round, a state showed `turn` with `admitted: []`).
  `queue.admitted` is `[showTimeMs, count]`, admissions at one show time together. Added to `you`:
  `suggestedSeatId` (the best free seat now, while choosing: what the "Take row F, seat 12" button
  sends with `fallback: "next_best"`) and `outcome` (why a buyer is done: `ticket`, `sold_out`,
  `turn_lost`, `left` and so on). The shapes: `hold` is `{ holdId, seatId, heldUntilMs,
  extensionsLeft }`; `payment` is `GET /payments/{id}`'s without the ticket, whose `staged` is what
  the payment's `202` said, kept by the show (`payments.staged` records only that the first call
  carried the header, M3's review); `ticket` is the `201`'s. `phase` is `ended` once the show is
  ending or has ended, and `result` follows with the check. `nextPollMs` is 1,000, or 5,000 for a
  crowd's buyer still waiting (Section 12). `shared/state.example.json` is a real answer, captured by
  `scripts/play.mjs --example` just after the staged `202` on the dev engine (`TASKS.md`), only its
  arrays put on one line each; `ApiContractTests` checks that a real answer has its shape.
- An ended show. The engine keeps a compact record of it (`EndedShow`: each HTTP buyer's last view,
  their staged payments, the counters and the result) until the container sleeps, a few hundred
  bytes for the visitor instead of the running show's 3,000 bots. An action with a new key answers
  `410 show_ended` with `endReason`, which the key keeps like any final answer; a key that already
  has an answer replays it with `Idempotency-Replayed: true`, and the same key with another request
  is `422 idempotency_key_reused`. A pay request whose key a `202` left retryable resumes its
  payment, but a show that is over (ending, or ended) takes no new payment and makes no new charge
  (`PaymentService.payAfterEnd`, 6.4): the charge an earlier call made is settled, sold while the
  show's end still keeps the hold for the open payment (`201`, `settledBy: "retry"`,
  `retryFoundCharge: true`) and refunded if the hold is gone; a payment the bank never charged has
  its key voided, is cancelled and answers `410 show_ended`. That is what the reconciler would have
  done with the payment. A pay request to a show that is ending, which the show itself refuses with
  `show_ended`, takes the same way. Its state has `phase: "ended"` and
  the result, and no more seat changes (the cursor stays the client's). If its check failed, its
  state answers `410` as well, so the page stops polling.
- Load-test routes (profile `loadtest` only, `CrowdController`): `POST /api/v1/test/crowds`
  `{ seats? }` answers `201 { showId, seed, settingsVersion, seats }` (whole rows of the usual
  length, 432 if not given; no bots; it takes a show slot, else `503 server_full`);
  `POST /api/v1/test/crowds/{showId}/buyers` answers `201 { showId, buyerId, buyerToken, state }`.
  Neither needs an idempotency key: they are not under `/shows`. A crowd's buyers then play through
  the show routes. They cannot skip (`not_in_queue`) or leave (`not_your_turn`: one buyer must not end
  a crowd's show, and a buyer leaving the queue while later places are admitted would count as passed
  over, 6.6); `away` does nothing for them; 1 in 10 have their first payment staged, from a stream of
  the show's seed. Without the profile both routes answer `404`.

### As built in M6 (`worker/`)

- The Worker (`worker/src/index.ts`) answers its own refusals: `404` with no code for a path outside
  the table (`/api/v1/test/**` included), like the engine's own `404`; `405` with `Allow` for
  another method, `OPTIONS` included; `403 forbidden_origin`; `400 invalid_request` for a body over
  2,048 bytes (by `Content-Length`, then by reading at most one byte more) or a non-empty `POST` body
  that is not `application/json`; `429 rate_limited` with `Retry-After: 60`; and `500 internal_error`
  with an `errorId`. A route keeps only its own query parameters (`since` for `/state`).
- `GET /status` answers `{ engine, awakeForMs, boxOffice, reopensAt, typicalWakeMs, wakesMeasured,
  latestWakeAt, latestWakeMs, budget: { usedTodayMs, closesAtMs, stopsAtMs }, limits: {
  showsPerHourPerVisitor, showMinutesPerDayPerVisitor, sleepsAfterLastShowMs, awakeMinutesPerDay },
  hostColo }`. `engine` is `asleep`, `waking`, `ready` or `restarting` (draining or stopping);
  `awakeForMs` counts from ready; `reopensAt` (the next 00:00 UTC) is set only while the box office
  is closed; `typicalWakeMs` is the median of the last 20 measured wakes, `null` before the first,
  and `latestWakeMs` the newest of them. `hostColo` is where the object runs: in production the
  object fetches `COLO_TRACE_URL` (`https://www.cloudflare.com/cdn-cgi/trace`, a `vars` entry of
  `wrangler.live.jsonc`) and stores the trace's `colo` line once known, asking at most once a minute
  until then; it stays `null` in development, which sets no URL (changed in Step 2, 2026-12-09:
  `latestWakeMs` and `hostColo` added for M9's records, `awakeHoursPerDay` became
  `awakeMinutesPerDay` with the 45-minute budget).
- `POST /wake` answers `202 { engine: "waking", prewake: true }`, `200 { engine: "ready", prewake:
  true }`, `200 { engine: "restarting", prewake: false }` while draining or stopping, `200 { engine:
  "asleep", prewake: false }` after 20 show-less wakes today, or `503 closed_for_today`. It answers
  with the engine's state after its readiness probe, not with the probe's answer (changed after M6's
  second review: a probe answered ready while the alarm stopped the wake gave `200 { engine: "ready",
  prewake: true }` for a stopping engine); a wake whose container exited meanwhile answers `200 {
  engine: "asleep", prewake: false }`.
- `GET /engine/stats` answers `{ engine, runningShows, stats, ageMs }`: the engine report's `stats`
  and running count, never its shows, whose visitor hashes stay in the Durable Object. While
  stopping it answers `503 engine_asleep`, as after the exit, and asks the engine, which is shutting
  down, for no report; it decides on the wake as it is after a refresh it waited for (added after
  M6's third review: a refresh that came back after the stop signal answered `200` with the stopping
  engine's numbers). How the copy is refreshed: Section 9.
- While stopping (the 10 s between `signal(15)` and `destroy()`), `GET /status` answers `restarting`
  at once, with no readiness probe: the probe would mark nothing, and the page's request would wait
  for a stopping engine's answer, often one stopped for not answering readiness in 90 s (a test since
  M6's third review). A new show gets `503 engine_restarting`, as during a drain. A `POST /shows`
  checks for a stop or a drain again after waiting for readiness, just before it is forwarded (added
  after M6's review: a request that waited while the alarm stopped the wake was forwarded to a
  stopping engine, which made the show, so the visitor got `201` and then `404`); a wake that ended
  meanwhile gets `503 engine_waking`. Since M6's second review it checks the day's budget and the
  visitor's limits again there too: a request whose wait for readiness crossed 2 h 50 min was
  forwarded, and one that waited while the same visitor's other Join made their 10th show of the hour
  made an 11th. From then until its show is counted, the request counts as a show of the visitor's
  hour (in memory, by idempotency key, so a retry with its own key is not refused for it): two Joins
  of one visitor at once each passed the limit at 9 shows. Since M6's third review such a request
  also counts against the visitor's day, as a show running since it was forwarded, and one whose
  answer was lost goes on counting after it has been answered, until the object knows whether its
  show was made (Section 9, Joins whose answer was lost). Since M6's fourth review a refusal's
  `Retry-After`, and the day's `reopensAt`, is the earliest the refusal may end: a minute at most
  when such requests tip the count, and (since its fifth review) when the day's count reaches 30
  minutes only with show time that a later engine report may take back: a show's time since the
  object last knew it ran, known from the asking of reports and never from an answer's arrival
  (since its sixth review); so a retry then may meet a second `429` that gives the counted shows'
  time, or, in one corner, a minute again (Section 9).

## 6. Engine rules and how each guarantee is enforced

### 6.1 Show lifecycle and the show clock

- `POST /shows` creates the show: 432 `seats` rows, 3,000 bot plans from the show's seed, and the
  visitor. Doors open at 3 s of show time. 360 bots are in the waiting room at doors open; the
  other 2,640 arrive after that on the seeded schedule.
- If the same visitor (`X-Visitor`) already has a running show, that show ends first with reason
  `replaced`: its bots stop, its holds are released and its payments settle as usual. One visitor
  has at most one running show (D15). Requests for a show are serialized per visitor, so two tabs
  cannot both slip in.
- The show clock (`ShowClock`) gives show time in ms. Speed is 1, or 8 while the visitor
  fast-forwards. Every timer in the show (bot think times, the gate, turns, holds, the sweeper)
  waits on this clock, and every SQL statement gets `:now` from it (D10). A speed change wakes all
  waiting threads so they recompute their wake-up time.
- Bots stop at sell-out or 3:00 of wall time after doors open (D21).
- The show ends, and the end-of-show check runs, when the bots have stopped and the visitor is
  done (ticket, sold out, turn lost, left or replaced). It also ends 60 s after the visitor's last
  poll (`quiet`), and in every case 30 min of wall time after it was created. Ending frees the
  show's slot. Holds still open are released.
- Away (D19): `POST /away` pauses the visitor's own turn and hold. Pauses add up to at most 3
  minutes per show. The engine stores what was left of each timer, pushes the hold's
  `held_until_ms` ahead by the pause time the visitor has left, so neither the sweeper nor another
  buyer can take it, and stops any fast-forward. A turn that starts while the visitor is away
  starts paused. The first poll after that restores the remaining times and counts the pause used.
  If no poll comes back before the pause time runs out, the show ends as `quiet`.
- At most 2 shows run at once (D15). Each show's work is bounded: 3,000 bots, 432 seats, 30 min.

As built in M4 (`dev.seatrush.engine.show`: `ShowService`, `LiveShow`; the HTTP API, the show
limits, away and quiet are M5's):

- Creating a show writes its `shows` row and the visitor's `buyers` row, starts its clock (show
  time 0), inserts its 432 seats, and starts it. The bots' rows are not written then: each bot's
  row is inserted when the bot joins the queue, with its place and first estimate (the waiting
  room's 360 in one batch when the doors open, the others in a batch per look as they arrive), so
  a bot that never arrives, because the show ended first, has no row.
- One conductor per show, a virtual thread, runs the queue on the show's clock, as 6.7 proposes for
  the queue: it waits for the doors, shuffles the waiting room, lets arrivals join, admits through
  the gate, ends turns that ran out, follows the visitor's hold as the database has it (below),
  keeps the bots' snapshot (6.5), stops the bots, and ends the show. It looks when the gate's
  next token or the next arrival is due, at once when a crowd buyer waits to be placed ("HTTP
  buyers" below), and otherwise 50 ms of show time after the last look began (a tick,
  `LiveShow.TICK_MS`); an end asked for (`leave`, a new show: "Ending early" below) cuts the wait
  short, and the show then ends with no further look. (Completed after M6's sixth review, which
  also covered M4's changes: the crowd buyer and the end asked for were left out.) A look's own
  work takes wall time, which during the visitor's
  fast-forward is 8 times as much show time, so looks can be further apart than a tick. On the
  seeded show (`InProcessShowTests`, three runs on 2026-12-06, 2,306 to 2,310 looks each), 46 to 49
  looks a run came more than 50 ms after the last at speed 1, at most 51 or 52 ms, and 55 to 57 at
  speed 8, at most 199 to 217 ms. (Corrected after M4's third review, which found "at least every
  50 ms" untrue, 51 and 212 ms on its run. No guarantee rests on it: the gate admits at most one
  buyer a look, and a late look's lateness is not carried, 6.2.) Buyers' steps change
  under one lock per show; no call to the database is made while holding it. A token the gate has
  already, which a look did not use, means the gate waits for seats, and the next look comes a tick
  later. (Changed after M4's review: such a token made the next look come 1 ms later, so while the
  gate waited for seats, as it does in the last seconds of every sold-out show, the conductor read
  the seat counts about once a millisecond of show time; 6.2 has the numbers.)
- Skip: show time runs 8 times faster from the visitor's skip until the visitor is admitted (or
  leaves the queue), then normally again; `shows.speed` records it. Only a visitor waiting in the
  queue can skip (`not_in_queue` otherwise). The row is written where the speed changes (the skip,
  the visitor's admission, the bots' stop, the show's end) and checked at every look, so a
  fast-forward that ends with the visitor done in the queue (a sell-out) or with the show is written
  at once. (Changed after M4's review: only the skip and the admission wrote it, and in those two
  cases the row said 8 until the show's end, after the wait for its payments.)
- Turns: an admitted buyer has a turn of 2:00 to hold a seat, extendable by 2:00 up to 10 times; a
  turn that runs out ends the buyer's show (`turn_lost`). A hold ends the turn; a hold that runs
  out, a release, or a pay request answered `hold_expired` gives the visitor a new turn of 2:00 (a
  bot leaves instead), unless every seat is sold (below, "The end"). A hold asked for while holding
  reaches the seat service, which answers `already_holding` (or, if that hold has run out, frees it
  first, 6.3); it answers the same for a buyer who has a ticket. (Changed after M4's second review:
  the seat service's one-hold-per-buyer index covers held seats only, so once a callback or the
  reconciler had sold the visitor's held seat, and before the conductor's next look at the payment
  (about a second of show time), a hold from the visitor was given a second seat, and a payment for
  it was charged, then refunded (`buyer_has_ticket`); `ReviewHoldAfterCaptureTests` shows it. The
  seat service now looks for the buyer's ticket in the hold's transaction, 6.3.)
- The visitor's hold, as the database has it. A hold whose time is up has not ended: until its seat
  is swept or taken, a payment open for it can still buy the seat (6.4, step 3), and on the callback
  and reconciler paths nothing tells the show. So once the visitor's hold's time is up, the
  conductor reads at every look, in one statement (`SeatService.HOLD_STANDING`, one snapshot), the
  seat and whether a payment is open for the hold, and sends the visitor back to choosing only when
  nothing can buy the seat with the hold any more: its seat swept, taken or released, or no payment
  open for it. Until then the visitor keeps their step (`paying` after a `202`, with `heldUntilMs`
  in the past), for at most about a second of show time when the sweeper runs (or until the payment
  settles). A seat sold with the hold, before or after its time was up, makes the visitor done with
  a ticket; while the hold has time left and its payment answered `202`, the conductor reads the
  same statement once a second of show time, for a callback or the reconciler capturing it. (Changed
  after M4's review: the conductor sent the visitor back to choosing as soon as the hold's time was
  up, before it looked at the payment, which it then no longer knew. A payment captured in the
  second before, or after the time was up but before the sweep, left a visitor who had a ticket
  choosing a seat again, with a new turn, and a second payment would have been charged, then
  refunded (`buyer_has_ticket`); `ReviewCapturedBeforeHoldEndTests` and `VisitorHoldTests` show
  both.)
- The end: the bots stop at sell-out (every seat sold) or 3:00 of wall time after the doors opened;
  buyers still queued or choosing then leave (`sold_out`, or `stopped`), except the visitor at 3:00,
  who stays and is admitted in turn. A buyer whose request is running when the bots stop is passed
  over, and the stop applies once the request has ended: a bot still choosing leaves, and at a
  sell-out so does the visitor, who would otherwise get a new turn (`hold_expired`, a hold that ran
  out) in a hall with no seat left. Once every seat is sold after the 3:00 stop (a payment still
  running then can sell the last seats), the visitor, queued or choosing, is done (`sold_out`) too.
  The show ends once the bots have stopped and the visitor is done (a ticket, sold out, turn lost),
  or 30 minutes after it was created. (The passing over and the sell-out after 3:00 were added after
  M4's second review. A visitor whose pay request answered `hold_expired` after the sell-out got a
  new turn, so the show stayed open and kept its slot (D15) for the 2:00 turn, or up to 22 minutes
  with extensions; a bot whose hold failed just after the 3:00 stop stayed choosing after its thread
  had ended, and the gate counted it until its turn ran out; and a visitor still queued when a sale
  after the 3:00 stop sold the last seat waited, never admitted, until the 30-minute ceiling.
  `ReviewTurnAfterSellOutTests` and `BotsStopTests` show the three.) Then it waits for its bot
  threads and the visitor's request in progress, closes its sweeper, releases the seats still held
  whose payment is not open (`SKIP LOCKED`, repeated, as 6.3 requires), waits up to 30 s for its
  payments to be settled, releases again what those payments left held, runs the check of 6.6,
  writes each buyer's outcome (`ticket` from the tickets themselves), the show's end and
  `show_results`, and leaves `OpenShows` if its payments were settled. (The second release was added
  after M4's review: a payment cancelled during the wait, one the bank never saw, left its seat held
  after the show, with the sweeper closed; `ShowEndReleaseTests`.)
- The engine sets the virtual-thread scheduler's parallelism to 2 in `main` unless the JVM was
  started with one, and logs at start the processors, that parallelism, the maximum heap and the
  collectors (Section 14's M9 row). The tests' JVM gets the same 2 from Surefire's `argLine`.

As built in M5 (`LiveShow`, `ShowService`; `ShowLimitsTests` runs each rule on a clock moved by hand
with the shipped limits, and a live run on the dev engine repeated them in real time, `TASKS.md`):

- The show limits (D15). `ShowService.createFor` makes one show at a time. The cap counts shows whose
  sale is on: a show that is ending (bots stopped, payments settling, check running) holds no slot,
  as "Ending frees the show's slot" says. The visitor's own running show is left out of the count
  first: if the others take every slot the answer is `503 server_full` and the visitor's show runs
  on; otherwise it ends (`replaced`) and the new one takes its slot. (Ending it first would leave a
  visitor of a full server with no show at all.) The engine report's `runningShows`, which idleness
  reads, counts every show until its check is done (Section 9).
- Ending early: `leave` (`visitor_left`), a new show (`replaced`) and the quiet rule (`quiet`).
  `leave` and a new show set the end under the show's lock; from then on the gate admits nobody,
  every action answers `show_ended`, and the conductor ends the show as soon as it sees the end: at
  once if it was waiting, for the doors or for its next look (setting the end wakes it), or else
  when the look under way is done, with no further look. The quiet rule is the conductor's own: the
  look that finds the page quiet ends the show. So the admissions made by then are those made
  "before the bots stopped" of 6.6, and a visitor who leaves the queue (outcome `left`) is never
  counted as passed over. A show that ends before its doors open reports `durationWallMs` and
  `durationShowMs` 0 (found in M5: a show replaced at once reported `durationShowMs: -3000`).
  (Corrected after M6's sixth review, which also covered M4's changes: this said the conductor ends
  the show "at its next look", and counted the quiet rule among the ends set under the lock.)
- Quiet (D21). Only a show created through the API watches its page (`LiveShow.watchPolls`); the
  in-process shows of M4's tests have none, and some move their clocks minutes on. A poll is
  `GET /state`. The show ends `quiet` 60 s (wall time) after the last poll; while the page has said it
  is hidden, not before `max(last poll + 60 s, away + pause left)`, so a page with little pause left
  still gets the ordinary minute. A crowd show goes quiet when none of its buyers has polled or joined
  for as long.
- Away (D19). The turn, which lives in memory, stops counting (what was left is kept); the hold's end
  is pushed ahead in the database by the pause left (`SeatService.PUSH_HOLD`, only a hold with time
  left, so a hold that has run out stays on sale); any fast-forward stops. The first poll after it
  counts the pause used and gives both back: the hold's end is pulled back by the part of the pause
  not used (`PULL_HOLD`), so the hold has what it had when the page hid. Both shifts are relative, so
  an extension made meanwhile keeps its two minutes, and a hold made while away (a request already
  on its way) is pushed by the pause left then, which the same pull leaves with its whole length; a
  turn that starts while away starts paused. Away for longer than the pause left, the time beyond it
  counts against both timers. The pushes and pulls are single statements outside the show's lock,
  serialized by a lock of their own, and the visitor's hold extension runs under that lock too, so
  that each of these statements writes its end to memory before the next one runs and memory keeps
  the end the database has. (Added after M5's review: an away whose push ran between an extension's
  statement and its write to memory lost the push in memory, and at the extension's end, within the
  pause, the conductor sent the visitor back to choosing while the database held the seat for them;
  `ExtendWhileAwayTests`.) Each of these statements also runs with the visitor marked busy, from
  before it reads show time until its end is in memory, and nothing ends the hold in memory from an
  end that one of them is moving: the conductor leaves a busy buyer's hold alone, and a pay request
  answered `hold_expired` sends an HTTP buyer back to choosing only when nothing else of theirs is
  running and the hold's end in memory has passed (otherwise the conductor decides at its next look,
  from the end then in memory). (Added after M5's second review: the away's push ran with no busy
  mark, so in the hold's last moment the conductor sent the visitor back to choosing from the old
  end while the database kept the seat held for them until the pushed end, 3 minutes on, and every
  new hold of theirs answered `already_holding`; `ReviewAwayPushAtHoldEndTests`. Checking the other
  paths that move or end a hold found the same end state three more ways: the push of a hold made
  while away, which had no busy mark either; and a pay request that found the hold run out while the
  away's push, or the visitor's extension (so since M4), had read show time just before the hold's
  end and then waited for the seat's row, a connection or another transaction's lock, before moving
  the end on; `HoldShiftRaceTests`. The pull at the first poll is marked busy as well, by the same
  rule; while it runs memory has the later end, so it could only make the conductor late, and no
  test fails without its mark.)
- HTTP buyers. The conductor follows every HTTP buyer's hold as it followed the visitor's (6.1 above):
  the visitor, or a crowd's buyers (Section 12). A crowd's buyer joins through `joinCrowd`: their row
  is written first, then they wait in the waiting room, or, once the doors are open, the conductor
  places them before its gate runs, as it places the bots; a join wakes the conductor at once.

### 6.2 Fair queue, the gate and the honest wait estimate

Rules:

- One place per buyer. Nobody re-enters. The visitor and the bots obey the same rules.
- At doors open the waiting room is shuffled (Fisher-Yates with the show's seeded
  `SplittableRandom`). After that, arrivals join the back: first come, first served.
- The gate runs on show time. It admits the buyer at the head of the queue when a token is
  available (12 a second), fewer than 40 buyers are choosing, and free seats outnumber buyers
  choosing. A held seat whose hold has run out counts as free, so a stalled sweeper cannot stall
  admissions. Admitted buyers get a 2:00 turn.
- The gate writes each admission's sequence number to `buyers.admission_seq`. The end-of-show
  check recomputes out-of-order admissions in SQL from `place` and `admission_seq` (6.6), apart
  from the gate's own code.

Estimate (D18):

- `estimateMs = ahead / rate`. `rate` is admissions over the last 10 s of show time. Until 2 s of
  history exist, it is the gate's set rate (12 a second), with `estimateBasis: "gate_rate"`, and
  the page says the estimate comes from the gate's speed. When the rate is 0 (the gate is waiting
  for seats to free up or for choosing buyers to finish), `estimateMs` is null and
  `estimateBasis` is `none`; the page says it can't estimate right now, and the wait log marks the
  buyer.
- Each buyer's first estimate (at doors open, or on arrival) and real wait (admitted minus
  max(arrived, doors open), in show time) are stored in `buyers`, with a flag when the wait
  overlapped a fast-forward. The end-of-show check publishes the median and 90th-percentile
  absolute error for waits that did not overlap a fast-forward, the same apart for those that did,
  the number of buyers who never got an estimate, and the visitor's own pair.
- Fast-forward does not change the order or the show-time wait. The page then says "in queue
  time". Show time runs 8 times faster, but bank calls and database work stay in wall time, so
  estimates made before a fast-forward are less accurate during it; that is why those waits are
  reported apart.
- When `ahead` is at least the free plus held seats, the state carries
  `likelySoldOutBeforeYou: true`, and the page says so plainly.

Tests: admission order equals queue order after the shuffle; the visitor's place over 10,000
shuffles from a fixed, printed master seed is spread evenly (chi-squared); estimates are logged for
every buyer; a rate of 0 gives no estimate; skip changes no order.

As built in M4 (`dev.seatrush.engine.queue`: `ShowQueue`, `WaitEstimator`; results in `TASKS.md`,
"Verified in M4"):

- The queue keeps its buyers in memory, by place; places start at 1, and a buyer who ever had one
  cannot get another. The visitor enters the waiting room first, then the bots; the shuffle is
  Fisher-Yates with the first stream split from the show's seed (the bots' plans come from the
  second).
- The gate's tokens: one comes due every 1/12 s of show time, and at most one waits. The due time
  is kept exactly, in units of 1/12 ms. An admission within a millisecond of its token's due time
  moves the next one on from that due time, so a conductor that looks at whole milliseconds keeps
  the rate at 12 a second (admissions 84, 83 and 83 ms apart) and not 11.9; an admission later than
  that, after the gate waited for seats or for the choosing cap, moves it on a whole token from the
  admission itself. So no second of show time holds more than 12 admissions, as D17 says. (Changed
  after M4's second review: the gate was a bucket of one token plus a millisecond's worth, full after
  any wait, which every sold-out show has, and a conductor looking whenever the next token was due
  then let 13 in within 999 ms; `ReviewGateRateTests` shows it. A conductor that wakes a millisecond
  or more late now carries none of that lateness, where the bucket carried up to a millisecond.)
  Since M4's third review a test holds the rate from below too: with each next token moved on from
  its admission, 84 ms apart (11.9 a second), every other test passed.
- The free seats the gate compares with the buyers choosing come from one statement
  (`SeatService.COUNTS`), in which a held seat whose hold has run out counts as free; it runs
  whenever the gate may admit, and otherwise at the first look 250 ms of show time or more after its
  last run, so up to a look's gap later than that (6.1): in two of the seeded show's runs of
  2026-12-06, at most 86 and 85 ms apart at speed 1, and 203 and 263 ms at speed 8. (Corrected
  after M4's third review: it said "at least every 250 ms".) "Choosing" means admitted and holding
  no seat. While the gate has a token and waits for seats, the statement runs at each look: a tick
  apart (6.1), and at each arrival while the bots arrive (2,640 over 60 s). Fresh counts
  are what keep the gate from letting in more buyers than seats, so it does not read them less often
  there. Changed after M4's review: such a look came 1 ms after the last, so the statement ran about
  once a millisecond of show time. On the seeded show without the visitor's skip, the review counted
  7,295 runs, up to 797 in a second of show time in the last 9 s before the sell-out; the fixed code,
  819, at most 49 in a second (`TASKS.md`, "Review of M4").
- The buyers choosing that the counts are compared with are counted just before the counts are read
  (or at the comparison, if more by then), and a release that is running counts its buyer as choosing.
  A hold that commits between the read and the comparison has taken a seat the counts still have
  free, and its buyer has left the buyers choosing; a release frees its seat when it commits, but its
  buyer is back to choosing only once the release has returned to the show. Compared with the buyers
  choosing at the comparison, either one let in a buyer for whom no seat was free. (Changed after
  M4's second review; `ReviewGateFreeSeatsTests` shows the hold, `GateChoosingTests` the release.)
- Each admission is written (`admission_seq`, `admitted_at_ms`, the fast-forward flag) in a short
  write of its own, one buyer row, and only then can the buyer hold a seat or pay, so the buyer's
  own holds and payments, whose foreign keys lock that row, come after it (6.3, "The buyer's row").
  A bot's thread waits for the write before it starts; the visitor sees the turn as soon as the gate
  lets them in, and their first hold or payment waits for the write
  (`LiveShow.awaitAdmissionWritten`). Changed after M4's review: the visitor's hold did not wait,
  and one could commit before the admission's write. That was harmless (the write is one autocommit
  statement that keeps no other lock, so it could only wait for the hold's short transaction), but
  it broke this item's premise; `ReviewVisitorBeforeAdmissionWriteTests` shows it.
- The estimate's window is the last 10 s of show time, or the time since the doors opened if that
  is shorter, both ends included (an admission at the moment the doors open counts). The first
  estimate goes into the buyer's row with its basis; `none` leaves `first_estimate_ms` empty, which
  is how the wait log marks the buyer. A wait overlapped a fast-forward if any fast-forward started
  before the admission and ended after the wait began. "The number of buyers who never got an
  estimate" (`noEstimate`) counts every buyer so marked, admitted or not (since M4's review; it
  counted admitted buyers only, Section 5).
- Measured on the seeded show here (`TASKS.md`, four runs): the estimates of waits that overlapped
  the visitor's fast-forward were off by 833 to 1,048 ms at the median, against 13 to 25 ms for
  those that did not, as the item above predicts: at 8 times the speed, the conductor's database
  work in wall time is 8 times as much show time.

### 6.3 Holds and turns that expire

- A hold is one conditional update (D9):

```sql
UPDATE seats
   SET status = 'HELD', hold_id = :holdId, held_by = :buyerId,
       held_until_ms = :now + :holdMs, hold_extensions = 0
 WHERE show_id = :showId AND seat_id = :seatId
   AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now));
-- 1 row: the seat is yours. 0 rows: someone else holds it or bought it.
```

- Every statement that compares a `*_ms` column with `:now` also filters on
  `show_id = :showId`, because each show has its own clock (D10). A unit test finds every SQL
  statement that uses `:now` and fails if one lacks the filter. Built in M2
  (`ShowFilterCheckTests`): it reads the engine's sources (every Java string literal and text
  block outside comments, literals joined by `+` taken as one, and each statement of the `.sql`
  files) and checks each statement scope by scope. The scopes are the statement, each subquery in
  brackets, each branch of a `UNION`, `INTERSECT` or `EXCEPT`, and each statement after a `;`. A
  scope that uses `:now` needs its own `show_id = :showId` after its `WHERE` (or `ON`), and no
  other scope's filter counts for it: not a subquery's for the statement around it, nor the other
  way round, nor one branch's for another. (Changed after M2's review: the branches of a set
  operation shared one scope, so one branch's filter covered another branch's `:now`. No statement
  had a set operation.) There is no exception, so a statement that only stores a show time names
  it otherwise: the ticket insert uses `:issuedAtMs`. It reads text, not the logic of the `WHERE`;
  the two-show test checks the behaviour.
- An expired hold can be taken at once through that `WHERE`, even before the sweeper runs. Each
  show runs its own sweeper every second of its own show time:

```sql
UPDATE seats
   SET status = 'FREE', hold_id = NULL, held_by = NULL, held_until_ms = NULL
 WHERE show_id = :showId
   AND seat_id = ANY (ARRAY(SELECT seat_id FROM seats
                             WHERE show_id = :showId AND status = 'HELD' AND held_until_ms <= :now
                             FOR UPDATE SKIP LOCKED))
   AND status = 'HELD' AND held_until_ms <= :now
RETURNING seat_id;
```

  It emits the changes into its own show's stream only, and catches, counts and logs whatever a
  sweep throws, errors included, so a failed sweep is simply repeated a second later. Expiry never
  depends on the sweeper: the hold statement takes expired holds, and the gate counts them as
  free. (M2: the first sweep comes one second after the sweeper starts; a jump in show time gives
  one sweep at the new time, not one for each second missed; the seats a sweep frees go into the
  stream in seat order, since `RETURNING` follows the scan.)
- Changed after M2's review, which found two faults in the sweeper. First, the sweep was the plain
  `UPDATE ... WHERE show_id = :showId AND status = 'HELD' AND held_until_ms <= :now`, which waits
  for each locked row while it keeps the rows it has already freed, and so could deadlock with a
  hold ("What a hold waits for", below). It now skips rows another transaction has locked
  (`SKIP LOCKED`), so it never waits for a lock, and leaves them to the next sweep: whatever that
  transaction does, a hold that is still run out is freed a second later, and can be taken before
  then. The subquery is an array, so it runs once, before the update, whatever plan PostgreSQL
  picks (an `InitPlan`); written `IN (...)`, the review's candidate, one plan here put it on the
  inner side of a nested loop, which runs again for each outer row. The statement around it checks
  the state again, as the fallback's does below. Every row the subquery locked passes that check
  (the subquery read it in the same snapshot, and checked its newest version when it locked it),
  so the sweep frees exactly the rows it locked; the check makes the outer statement use `:now`,
  so the statement check holds its show filter too. Second, the sweeper caught only exceptions, so
  a sweep that failed with an `Error` (a class that fails to initialize, a feature a native image
  lacks) ended its thread, and the show was never swept again.
- Every seat change goes into its show's stream from a `beforeCommit` callback of the transaction
  that made it: after its statements, while it still holds the seat's row lock. Another change to
  the same seat waits for that lock, so for each seat the stream's order is the order of the
  commits, and a change that rolls back never reaches the stream. (Added in M2. A commit that fails
  after that point, because the connection or the database failed, would leave a change in the
  stream that did not happen.) The concurrency test replays each show's stream and finds every
  seat's final state.
- A partial unique index allows one held seat per buyer: `UNIQUE (show_id, held_by) WHERE status
  = 'HELD'`. A hold first frees that buyer's own expired hold (same show filter), in a short
  transaction of its own that commits before the hold. Changed in M2 (the design said the hold's
  transaction): there, two buyers each going for the other's seat once both their holds had run
  out would each keep the lock on the seat it freed while its hold waited for the other's lock, a
  deadlock that PostgreSQL ends by aborting one of them. `SeatServiceTests` reproduces it (SQLSTATE
  `40P01`).
- A buyer who has a ticket holds no seat: the hold answers `already_holding`, as for a held seat
  (added after M4's second review). The index covers held seats only, so once a buyer's held seat
  had been sold (on the callback or reconciler path, which tell the show nothing at once, 6.4) the
  buyer could hold another, and a payment for it was charged, then refunded by layer 2
  (`buyer_has_ticket`). The ticket is looked for in the hold's own transaction, after the update
  that took the seat, in a statement of its own (`SeatService.HAS_TICKET`), and the hold is rolled
  back if there is one. Before it, the look could miss a sale that commits in between; after it,
  the look sees every ticket the buyer can get from an earlier hold. A sale needs the buyer's seat
  `HELD` with that hold, and the update has either met a seat still held for the buyer in the index
  (the hold fails, `already_holding`) or waited there for the transaction changing that seat, a
  sale included, to commit; under Read Committed the look, a later statement, reads that commit.
  It adds no wait: a plain read. When the update takes no seat, the statement that looks for the
  buyer's held seat looks for a ticket too (`HOLDS_OR_HAS_TICKET`), so a buyer with a ticket gets
  `already_holding` whatever seat they ask for, and the attempt is not counted as a try at a taken
  seat. `SeatServiceTests` has both, the wait in the index with a sale held open; the model test's
  model (`SeatModel`) has the rule. Layer 2's `tickets_one_per_buyer` now acts only if this fails
  (6.5).
- What a hold waits for. Corrected after M2's review: this item said that, freed first, "a hold
  waits for at most one row lock and keeps none while it waits", which is false. A hold first waits
  for the row lock of the seat it asks for, keeping nothing. Then, keeping that seat's lock, it can
  wait in `seats_one_hold_per_buyer` for a transaction that is changing the buyer's own held seat,
  if that seat's hold still had time left at the show time the hold read (otherwise the hold freed
  it first). That transaction is the sweep, a request of the same buyer (an extension, a release, a
  sale, or another hold freeing it first), or another buyer's hold taking the seat over. The review
  reproduced a deadlock with the sweep as it was: the hold kept the seat it was taking while it
  waited for the sweep, and the sweep, keeping the buyer's own seat, which it had freed, waited for
  the hold's seat. PostgreSQL aborted one of the two (`40P01`), so either `hold()` threw instead of
  answering or the sweep failed (`ReviewHoldSweepDeadlockTests`). Now the sweep skips locked rows
  and never waits, and a request of the same buyer changes only that one seat in its transaction.
  Only another buyer's hold can wait while it keeps a seat, as this one does, and it read the show
  clock later than this one (it found the hold run out where this one found it live). A cycle of
  holds would need each to have read the clock later than the one before it, so a hold cannot be
  part of a deadlock. This is reasoning, checked by
  `ReviewHoldSweepDeadlockTests` and the deadlock test in `SeatServiceTests`, not proven by them.
  Code added later must keep to it: whatever keeps a seat's lock must not then wait for another
  seat's (M3's sale inside `settle()`, M4's release of a show's open holds).
- The buyer's row, which the item above left out (added after M3's second review). A hold, the pay
  request and the sale each write a row whose foreign key refers to `buyers (show_id, id)`: the
  seat's `held_by`, the payment's and the ticket's `buyer_id`. Each check takes `FOR KEY SHARE` on
  the buyer's row once the row being written is locked, so it can wait, keeping the seat's lock
  (and the sale its payment's too), for a transaction that holds `FOR UPDATE` on the buyer's row.
  PostgreSQL takes that lock for an update that changes a column of a full unique constraint
  (`admission_seq` in `buyers_one_admission`, `place` in `buyers_one_place`), for a delete, and for
  `SELECT ... FOR UPDATE`; an update of other columns takes `FOR NO KEY UPDATE`, which these checks
  do not wait for. Nothing in the engine takes it yet; only tests do, on purpose
  (`ReleaseWhilePayingTests`, to pause a pay request, and the test below). M4's admissions write
  `admission_seq`, so an admission transaction must not wait for a seat's lock or a payment's: a
  hold, pay request or sale of the same buyer could be waiting for it, and the two would deadlock.
  `BuyerRowLockTests` shows the wait: a hold whose buyer's `admission_seq` was being updated waited
  for that update, with its seat locked (another transaction's `NOWAIT` lock on the seat failed
  with `55P03`), and an update of `outcome` did not make it wait.
- Holds and turns last 2:00 of show time. `extend` adds 2:00, up to 10 times (D19). Bots never
  extend. (M2: an extension adds 2:00 to the hold's end, only while the hold has time left; a hold
  past its end answers `hold_expired`.)
- Release is refused while that hold has a payment `PENDING` or `UNKNOWN`. Built in M3 in two
  steps, in one transaction: lock the buyer's held seat (`SELECT ... FOR NO KEY UPDATE`), then look
  for such a payment in a statement of its own, then free the seat. The pay request holds the same
  lock while it records its payment, so a release that waited for it sees the payment: under Read
  Committed each statement reads the newest commits. Looked for inside the release's own update
  (`... AND NOT EXISTS (SELECT ... FROM payments ...)`), the payment would be read from the
  statement's snapshot, taken before the wait, and missed; a broken copy written that way released
  a seat whose payment had just been recorded (`ReleaseWhilePayingTests`, TASKS.md). The lock is
  `FOR NO KEY UPDATE`, an update's own lock, so the foreign-key checks of rows that refer to the
  seat (payments, tickets) do not wait for it. A release keeps one seat's lock and waits for none
  other, as this section requires. Both halves are tested: a release that waits for a transaction
  of the test's own, which locks the seat and records a payment, and, since M3's review, one that
  waits for the real pay request, paused while it records its payment (another transaction keeps
  the buyer's row locked, so the payment's foreign key to the buyer waits). A copy whose pay
  request read the hold without the lock failed that test alone, its release answering `Released`
  at once, and passed the other 158 (TASKS.md, "Review of M3").
- A buyer whose hold ran out goes back to choosing with a new 2:00 turn. A buyer whose turn ran out
  leaves the queue. (M4, after its review: the visitor goes back once nothing can buy the seat with
  the hold any more, since until the sweep a payment open for it still can; 6.1, as built.)
- The suggested seat: the "Take row F, seat 12" button sends `{ seatId, fallback: "next_best" }`.
  If that seat is gone, the same request holds the best free seat left, in one statement, and the
  answer says `fellBack: true`:

```sql
UPDATE seats
   SET status = 'HELD', hold_id = :holdId, held_by = :buyerId,
       held_until_ms = :now + :holdMs, hold_extensions = 0
 WHERE show_id = :showId
   AND seat_id = (SELECT seat_id FROM seats
                   WHERE show_id = :showId
                     AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now))
                   ORDER BY best_rank LIMIT 1
                   FOR UPDATE SKIP LOCKED)
   AND (status = 'FREE' OR (status = 'HELD' AND held_until_ms <= :now))
RETURNING seat_id;
```

  A seat picked on the map is held exactly as picked, with no fallback. Bots don't use the
  fallback; they pick from their snapshot (6.5).
- When a hold attempt fails, the engine classifies it. A `race` is a failed attempt whose seat was
  taken after the attempt started (two buyers went for the seat at the same moment); any other
  failed attempt is a try at a seat someone already had (`triedTakenSeats`). Changed in M2, to keep
  `races` a lower bound: the engine keeps, per seat in memory, the newest hold that committed and
  the time taken just before its commit (a sale keeps its hold's time), and each attempt reads its
  seat before its conditional update. The attempt is a race if that read found the seat free (or
  held, with the hold run out), since another hold or sale then committed between the read and the
  update; or if the read found a hold that committed after the attempt started. The design compared
  the attempt's start with the newest commit time of the seat, hold or sale. That counts as races
  attempts that were not: any attempt in flight when a held seat's sale commits, though the seat
  was taken before it started, and an attempt whose seat changes hands again between its failure
  and its look at the time. Every attempt counted now is a race; attempts that start between a
  hold's time and its commit count as tries at taken seats. The read before the update also feeds
  `botAttemptsOnHeldSeats` and `botAttemptsOnYourSeat` (M4): it gives the seat's status and holder.
  Two `SeatServiceTests` show races: one through PostgreSQL's row lock (the seat read as free, the
  update waiting for another transaction's lock), one through the start time.

### 6.4 Payments taken once, and recovery from a provider timeout

States: `PENDING` (recorded; the bank has not answered), `UNKNOWN` (the bank call timed out or
failed), `CAPTURED` (charged, ticket issued), `REFUND_DUE` (charged, but the hold was lost),
`REFUNDED`, and `CANCELLED` (the bank never charged it, and its key is voided). Moves:
`PENDING -> UNKNOWN`; `PENDING | UNKNOWN -> CAPTURED | REFUND_DUE | CANCELLED`;
`REFUND_DUE -> REFUNDED`. Every move is a conditional `UPDATE ... WHERE status IN (...)`, so
states only move forward and a duplicate signal does nothing.

Four paths can learn that a charge went through: the bank's answer to the pay request, the
visitor's retry, Pretend Bank's callback and the reconciler. They can arrive in any order, and
every one of them calls `settle()` (D36).

`settle(paymentId, charge, source)`, one short transaction:

1. `SELECT ... FROM payments WHERE id = :paymentId FOR UPDATE`. A second settle of the same
   payment waits here, then reads the newest row.
2. If the payment is already `CAPTURED`, `REFUND_DUE`, `REFUNDED` or `CANCELLED`, return its
   outcome (for `CAPTURED`, the existing ticket and the `settledBy` it was settled by) and change
   nothing.
3. Otherwise run `UPDATE seats SET status = 'SOLD', sold_to = :buyerId WHERE show_id = :showId
   AND seat_id = :seatId AND hold_id = :holdId AND status = 'HELD'`. A hold past its time that has
   not yet been swept or retaken still counts; with the sweeper running, it is at most a second
   of show time late.
   - 1 row: insert the ticket, set the payment `CAPTURED` with `settled_by = :source`, commit,
     answer `201`.
   - 0 rows: the hold is gone (it ran out, was released, or its show ended). Set `REFUND_DUE`
     with `next_check_at` now, and commit. Then, outside the transaction, refund at the bank and,
     if that works, move `REFUND_DUE -> REFUNDED` with a `refunds` row (`UNIQUE (payment_id)`).
     The answer is `409 hold_expired` with `refund.status` `refunded`, or `will_refund` if the
     refund call failed; the reconciler then finishes it, and the next poll shows it.
4. If the ticket insert hits a unique constraint, the transaction rolls back and the constraint
   decides what happened:
   - `UNIQUE (payment_id)`: this payment already has its ticket. Return it. (The row lock should
     make this impossible; it is defence in depth.)
   - `UNIQUE (show_id, seat_id)`: another payment's ticket holds the seat, so layer 1 failed
     (6.5). `secondTicketsRefused` counts it, the engine logs one line, and the payment takes the
     refund path in a new transaction.
   - `UNIQUE (show_id, buyer_id)`: the buyer already has a ticket from another payment. Refund
     path.

   Built in M2 as `SeatService.sell`, the step `settle()` will call: the conditional update of
   step 3 and the ticket insert, in the caller's transaction (its own if there is none). It
   answers `Sold` with the ticket, or `HoldGone` for 0 rows. A unique violation propagates as
   `TicketRefusedException`, whose reason comes from the constraint's name as PostgreSQL reports it
   in the driver's error (`tickets_one_per_payment`, `tickets_one_per_seat`,
   `tickets_one_per_buyer`), not from the message text; the sale step counts
   `secondTicketsRefused` and logs its one line, and the caller's transaction rolls back. The
   ticket's show time is `:issuedAtMs` (6.3, the statement check).

On the request paths (the answer and the retry) the outcome becomes the HTTP answer; on the
callback and reconciler paths it reaches the visitor through the next poll of `/state`. (M4: the
show's conductor reads the visitor's hold and its payment from the database once a second of show
time while the payment is open, and at every look once the hold's time is up, so a capture on those
paths makes the visitor done with a ticket; 6.1, "The visitor's hold".)

`cancel(paymentId)` locks the payment the same way and moves `PENDING | UNKNOWN -> CANCELLED`,
only after the bank has confirmed a void.

How a payment runs:

1. Claim the idempotency record (Section 5). In one short transaction, insert a `PENDING`
   payment under `UNIQUE (hold_id) WHERE status <> 'CANCELLED'`: one live payment per hold,
   whatever keys the client sends. The record keeps the payment id. Commit before the bank call,
   so the local record exists whatever happens next.
2. Call Pretend Bank (`POST /bank/charges`, key = payment id; connect 1 s, read 4 s).
3. A charge in the answer: `settle(…, "answer")`.
4. Timeout or connection error: in a short transaction, set the payment `UNKNOWN` with
   `next_check_at` 20 s ahead, `WHERE status IN ('PENDING', 'UNKNOWN')` (a retry that times out
   finds it `UNKNOWN` already). If that changes 0 rows, another path has settled the payment:
   answer with its outcome. Otherwise mark the key retryable and answer `202 unknown`, with
   `staged` true only if this attempt carried the scenario header and its read timed out
   (Section 5). The hold is kept and not extended (D20).
5. A retry with the same key finds the payment through its idempotency record. If the payment is
   settled, it answers with the outcome. If it is `PENDING` or `UNKNOWN`, it calls the bank again
   with the same bank key (the bank's `POST` is idempotent per key), then `settle(…, "retry")`. If
   the bank says the key was voided, it calls `cancel()`; then, if the hold is still the buyer's,
   it starts a new payment for the hold (a new id, so a new bank key) and records it on the
   idempotency record.
6. Pretend Bank's callbacks reach a route on the loopback port (D37). Each is recorded once
   (`INSERT INTO payment_events (event_id, ...) ON CONFLICT (event_id) DO NOTHING`); only a new
   row goes on, to `settle(…, "callback")` for a charge event or to `REFUND_DUE -> REFUNDED` for
   a refund event.

No HTTP call inside a transaction: the bank client asserts that
`TransactionSynchronizationManager.isActualTransactionActive()` is false before every call, and a
test checks that a call from inside a transaction fails. A `@Transactional` pay method, or a
reconciler holding row locks across bank calls, cannot slip in.

Pretend Bank (in-process, own schema `bank`, own pool of 3 connections, `127.0.0.1:8090`):

- `POST /bank/charges` with a key: `INSERT ... ON CONFLICT (key) DO NOTHING`; if nothing was
  inserted, it reads the existing row (a new statement, so the committed row is seen) and returns
  it with `replayed: true`, or with `voided: true` if the row is a void. One key, at most one
  charge.
- `GET /bank/charges/{key}`: the row, or `404`. `GET /bank/payers/{payerRef}/charges?show={id}`:
  that payer's charges, for `chargeCount`.
- `POST /bank/charges/{key}/refund`: one refund per charge (`bank.refunds UNIQUE (charge_id)`).
- `POST /bank/charges/{key}/void`: `INSERT (key, status 'VOIDED') ON CONFLICT (key) DO NOTHING`,
  then returns whichever row exists. If a charge got there first, the answer is that charge and
  the caller settles it; if the void got there first, any later charge with that key is refused.
  A void never changes a charge.
- Staging (said on the page): the scenario header `answer-late` makes it commit, then answer after
  6 s. The engine sends it on the visitor's first payment in each show and on 8 in 100 bot
  payments (seeded).
- Callbacks come from `bank.outbox`, two copies of each event: the first due 2 s after the bank
  answered (10 s after a late answer, so the visitor's retry normally comes first), the second 1
  to 3 s after that (seeded). For a refunded charge, the refund event is sometimes sent before the
  charge event. Duplicate delivery therefore happens in every show the visitor pays in; reordered
  delivery whenever a charge is refunded, and in the fault-injection tests.

The reconciler runs every 2 s of wall time and serves every show, so `next_check_at` is wall-clock
time from an injected `Clock`:

1. It leases up to 20 payments in one short transaction, and commits. As built in M3 (the design
   wrote `id IN (SELECT ...)` and served every payment in the database; the subquery is now an
   array that runs once, as the sweep's became in M2's review, and the lease takes only the shows
   this engine runs, for the reasons in the notes below):

```sql
UPDATE payments
   SET next_check_at = :wallNowMs + :leaseMs, attempts = attempts + 1
 WHERE id = ANY (ARRAY(SELECT id FROM payments
                        WHERE status IN ('PENDING', 'UNKNOWN', 'REFUND_DUE')
                          AND next_check_at <= :wallNowMs
                          AND show_id = ANY (CAST(:showIds AS uuid[]))
                        ORDER BY next_check_at LIMIT :batch
                        FOR UPDATE SKIP LOCKED))
   AND status IN ('PENDING', 'UNKNOWN', 'REFUND_DUE')
RETURNING id, status, created_at_wall_ms;
```

   No row stays locked while the bank is called, so a visitor's retry never waits on the
   reconciler.
2. For each leased payment, outside any transaction, in the order `RETURNING` gives them (no fixed
   order; nothing depends on it, Section 12's model test says why):
   - `PENDING` or `UNKNOWN`: `GET /bank/charges/{key}`. A charge: `settle(…, "reconciler")`. No
     charge and the payment is under 30 s old: nothing yet (the lease brings it back). No charge
     and older: void the key; a void answer leads to `cancel()`, a charge answer to
     `settle(…, "reconciler")`.
   - `REFUND_DUE`: refund at the bank (keyed, so a repeat is harmless), then `REFUNDED`.
3. Its bank calls use Spring Framework 7's `@Retryable` (3 tries, jitter), outside transactions;
   the 30 s lease outlasts them.

The money invariants, checked at the end of every show (6.6): every ticket has exactly one net
charge at the price, from its own buyer (`ticketsWithoutOneCharge`); no buyer is charged twice, that
is, has two or more net charges, a buyer having at most one ticket (`chargedTwice`); every charge
has a ticket or a refund (`chargesWithoutTicketOrRefund`). The first and the last together keep the
rule the design gave `chargedTwice`, that no buyer's net charges exceed the price times their
tickets: with both at 0, each net charge is the price, from the buyer of a ticket of its own.
(Changed after M3's second review: `chargedTwice` was that rule, so a buyer charged once without a
ticket counted as charged twice, and the page would have said "charged twice"; and the first count
did not compare the payer, which only that rule had caught.)

Each order of events has its own test (M3): the callback before the engine's timeout, between the
timeout and the retry, and after the retry; the reconciler before the retry; the retry and the
reconciler at the same moment; a void racing a late charge, in both orders; a capture after the
hold was lost; and a retry after a `202`, which must not meet `409 request_in_progress`. Results
and dates are in `TASKS.md` ("Verified in M3").

As built in M3 (`dev.seatrush.engine.payments`, `dev.seatrush.engine.bank`), where it adds to or
departs from the above:

- Recording the payment (step 1): the request first looks for the hold's live payment and, if
  there is one, takes it as its own (a second key for the same hold gets the same payment, so one
  charge). Otherwise it locks the buyer's held seat, with time left (`held_until_ms > :now`,
  filtered on `show_id`), `FOR NO KEY UPDATE`, and inserts the payment while it holds that lock, so
  a release waits and then refuses (6.3). No seat held with time left: it looks for the hold's live
  payment again, in a statement of its own, and takes it if there is one; only then
  `409 hold_expired`, with no charge. Two requests with different keys racing for one hold: the
  second insert meets `payments_one_live_per_hold` and takes the first's payment, or, if the first
  has already sold the seat with it, the second look finds that payment. The amount is checked
  first (`422 amount_mismatch`, a final answer). (Second look added after M3's second review: a
  second key paused between its first look and its lock, while the first key bought the hold,
  answered and stored `409 hold_expired`, "Your hold ran out", for a hold the buyer had just
  bought; `ReviewSecondKeyRaceTests`. Under Read Committed the second look reads the newest
  commits; the first read the payments before the other key recorded its own. One case is left,
  and its answers are each true when given: a payment another request is recording at the moment
  the lock finds the hold run out, its insert not yet committed, is not seen. That request read the
  show time before the hold ran out, and its payment may still buy the seat, since a sale needs
  the hold, not time left: step 3.)
- The scenario header goes only on the first bank call of a payment this request just made; a
  retry never carries it. A void answer on any call (not only a retry's) cancels the payment and,
  if the hold is still the buyer's, makes a new payment for it in the same request, without the
  header.
- Step 4 moves the payment to `UNKNOWN` and marks the key retryable in one transaction. A bank call
  that fails after another path settled the payment changes nothing: `timed_out` is set only by
  that move, so `recoveredFromTimeout` is fixed when the payment is settled, and every answer for
  it agrees. Changed after M3's review: such a call set `timed_out` too, so that the
  callback-before-the-timeout request would answer `true`; but a second key that had captured the
  payment while the first key's staged call waited had already answered, and stored, `false` for
  the same payment (`IdempotencyTests` now checks that the two answers are the same). The
  callback-before-the-timeout request now answers `false`: no call had timed out when the callback
  captured the payment, and the visitor never saw a `202`. The `202`'s `staged` also changed after
  the review: a staged call that failed without timing out (`bank_error`) said `staged: true`
  (`ReviewStagedFlagTests`). The column `payments.staged` still records only that the first call
  carried the header.
- A retry's capture records the bank's `replayed` for the retry's call in
  `payments.retry_found_charge` (V5): true if an earlier try had made the charge, false if the
  retry's call made it. The `201` carries it as `retryFoundCharge` (Section 5); the other paths
  leave it null, and a `CHECK` keeps it set exactly for payments a retry captured. (Added after
  M3's second review: a retry after a first call that never reached the bank made a new charge and
  answered the same `201` as one that found the first try's charge.)
- Step 5 for a payment whose hold is gone (changed after M3's second review). Every bank call but a
  payment's first now looks at the hold: the seat still `HELD` for it, run out or not, as the sale
  needs. If the hold is gone (its seat swept, or taken by another buyer once it ran out), the
  request makes no new charge for a seat it cannot sell. It asks the bank for the key (`GET`): a
  charge an earlier try made is settled, which refunds it at once (`409 hold_expired` with
  `refund.status`); no charge, and it voids the key and cancels the payment: `409 hold_expired` with
  no refund, as for a first request after the hold ran out. A late charge that reaches the bank
  before the void is the void's answer, and is settled and refunded. Before, the retry posted the
  charge, which made a new one when no earlier try had reached the bank, then found the hold gone
  and refunded it: money that moved only to go back (`VoidRaceTests`; TASKS.md has the fault run's
  numbers before and after). The hold can still go between the look and a charge; then the charge
  is refunded, as before.
- `settle()` and `cancel()` move the payment with conditional updates that return the new row; the
  payment's lock means they must match, and if one does not, `settle()` throws rather than go on. A
  broken copy of `settle()` without its "already settled" check showed this: the slower path tried
  to sell again, found the hold gone, and the refund move matched nothing, so the request failed
  loudly instead of refunding a captured payment (TASKS.md). After a refusal by layer 2 the reason
  goes on the payment (`refund_reason`: `hold_lost`, `seat_has_ticket`, `buyer_has_ticket`) and into
  its `refunds` row; layer 2's reasons answer `409 payment_refunded` (Section 5).
- Every path that finds the hold gone refunds at once, the callback path included; when the refund
  call gets no answer the payment stays `REFUND_DUE` (`will_refund`) and the reconciler, or the
  bank's refund event, finishes it.
- The callback route is `POST /callbacks/pretend-bank` on the bank's port. An event for a payment
  this engine does not have, or of a show it does not run, gets `404`, and the bank does not send
  it again. The event is recorded in a statement of its own before `settle()`; if `settle()` then
  fails, the second copy finds the event recorded and stops, and the reconciler settles the payment
  when it is due.
- The reconciler serves the shows this engine runs (`OpenShows`, filled by `SeatService.open`),
  given to the lease as one array (`show_id = ANY (CAST(:showIds AS uuid[]))`, so the number of
  shows never meets the driver's limit on parameters). In the engine that is every show in the
  database; in the tests, several Spring contexts share one database, and each must settle only
  its own. The lease's subquery is an array (`id = ANY (ARRAY(...))`), as the sweep's is (6.3), so
  it runs once whatever plan PostgreSQL picks, and the outer statement checks the state again.
  `@Retryable`: three tries in all (`maxRetries = 2`), 200 ms then 400 ms apart with 100 ms of
  jitter, only for `BankUnavailableException`; at most 3 x (1 s + 4 s) plus the delays, inside
  the 30 s lease. (Corrected in M5: Spring scales the jitter by the multiplier and never goes below
  the base delay, so the first wait is 200 to 299 ms and the second 200 to 599 ms, sampled 100,000
  times from Spring Framework 7.1.0's `ExponentialBackOff` with these settings; this read "up to
  100 ms of jitter" for both. `TASKS.md`, "Found in M5", has the test this broke.) The plain client, on the visitor's path, never retries. A run catches what one
  payment's step throws and goes on; an `Error` stops the run, as a crash would, and the payments it
  had leased come back when their lease runs out (the fault-injection run does this).
- Pretend Bank's late answer is a sleep after the commit, outside its transaction and its pool. Its
  callback sender (`PretendBankOutbox`) leases the events that are due with `FOR UPDATE SKIP LOCKED`
  and sends them in the order they fell due, outside the transaction; a `2xx` or `4xx` answer counts
  as sent, a `5xx` or no answer is sent again 1 s later. The second copy's gap (1 to 3 s) is fixed
  by the event's id, and "sometimes" for a refund's event means: about one key in two, fixed by the
  charge's key, has its refund's event due 1 ms before the charge's, if the charge's has not gone
  yet. A key used again for a different charge gets `422 key_reused`.
- Both background jobs, the reconciler and the callback sender, run on a virtual thread that waits
  between runs and is never interrupted during one (an interrupt closes the socket a JDBC or HTTP
  call blocks on); like the sweeper they catch, count and log whatever a run throws. They start
  with the engine (`seatrush.jobs.auto-startup`); the test contexts turn them off (Section 12). A
  thread loops only for the start that made it: a start that comes while a stop still waits for a
  run in progress, or after a stop that gave up waiting (30 s), gets a new thread, and the old one
  ends after its run. (Changed after M3's review: the old thread read the one "running" flag, which
  the new start had set again, and looped beside the new one. The engine stops the jobs only when
  it shuts down, so it could not happen there, and the leases would have kept two loops off the
  same payment or event.)
- Wall-clock times (`created_at_wall_ms`, `next_check_at`, `settled_at_wall_ms`, claims, the bank's
  due times) come from an injected `java.time.Clock` bean; a ticket's `boughtAtServerMs` is the
  payment's `settled_at_wall_ms`, so every path names the same time.
- A pay request once its show is over, ending or ended (added after M5's review,
  `PaymentService.payAfterEnd`; `PayAfterEndTests`, `ShowEndKeysTests`). The key decides first, as
  on a running show (D12): a stored answer is replayed, and a key that made no payment answers
  `410 show_ended`, which the key keeps. A key that a `202` left retryable takes its payment to an
  answer without a new payment or a new charge, as the reconciler would: the payment's bank key is
  looked up, and a charge found is settled as found (`retryFoundCharge: true`; sold while the show's
  end keeps the hold for the open payment, refunded if the hold is gone); no charge voids the key
  and cancels the payment, `410 show_ended`. A show that is ending refuses the request itself
  (`show_ended`), and the request then takes the same way. Before the fix, every pay request to an
  ended show answered `410` before its key was looked at, so a lost `201` could not be replayed,
  and "Try again" after the callback got `410` instead of its ticket (Section 4, "Payment with the
  staged timeout").

### 6.5 No seat sold twice

- Layer 1: a seat changes state only through one conditional update that checks its current state
  (6.3, and `HELD -> SOLD` only for the same `hold_id`). Under Read Committed, a concurrent update
  waits, then re-checks the `WHERE` on the newest row, so only one buyer can win.
- Layer 2: `tickets` has `UNIQUE (show_id, seat_id)`, `UNIQUE (show_id, buyer_id)` and
  `UNIQUE (payment_id)`. If layer 1 ever failed, the database would refuse the second ticket for
  the seat, the sale would roll back, the payment would be refunded, and `secondTicketsRefused`
  would count it (6.4). (M2: `UNIQUE (show_id, seat_id)` is the table's primary key,
  `tickets_one_per_seat`; see Section 7.) Since M4's second review, `UNIQUE (show_id, buyer_id)` has a
  layer 1 too: a buyer who has a ticket gets no hold (6.3), so a second ticket for a buyer is refused
  only if that check fails. Before, a buyer whose held seat had been sold could hold and pay for
  another, and this constraint refused its ticket in normal play.
- Between the two, the seat row's own CHECK (`seats_fields_match_status`, added in M2) refuses a
  row whose fields disagree with its status: a free seat names no hold, a held seat names its hold
  and holder but no purchaser, and a sold seat is sold to the buyer who held it. In M2's mutation
  runs (TASKS.md), a
  hold without its state check and a sale without its `hold_id` check both ran into it: the first
  would put a hold over a sold seat, the second would sell a seat held by another buyer. It does
  not stop a hold that overwrites another buyer's live hold; layer 1 does.
- The end-of-show check (6.6) compares the seat rows with the tickets: seats `SOLD` without a
  ticket, and tickets whose seat is not `SOLD` to the ticket's buyer (`seatLedgerMismatches`).
  Both must be 0. It also counts seats with more than one ticket, but only for the broken-path
  test: with the constraint in place that count is 0 whatever the booking code does, so the page
  does not offer it as proof.
- The check itself is tested against a deliberately broken booking path (test-only schema without
  the constraint, a hold without the state check, a sale without the `hold_id` check). The test
  must see seats with two tickets. A checker that cannot fail proves nothing. (M2: the test-only
  schema is a copy made by the same Flyway migrations, without `tickets_one_per_seat` and without
  `seats_fields_match_status`, which would otherwise refuse the broken path's writes; a test checks
  that the copy lacks those two and nothing else.)
- Bots pick from a shared snapshot of free seats about 1 s old, as a real seat map would show
  (read again at the conductor's first look 1 s of show time or more after the last, so up to a
  look's gap older; Section 8 has the measured ages. M4's third review found "up to 1 s old"
  untrue.) That is why their clashes are real. `SKIP LOCKED` is used only where any qualifying
  row will do: the reconciler's lease, the visitor's next-best fallback and, since M2's review, the
  sweep (6.3). Bots using it would never clash.

### 6.6 End-of-show check

It runs in SQL, once the reconciler has settled the show's payments (it waits up to 30 s, then
reports `checkComplete: false`). It writes `show_results` and fills `result`:

- `sold`: tickets.
- No seat sold twice: `secondTicketsRefused` (counted by the sale code when layer 2 acts) and
  `seatLedgerMismatches` (6.5). (M2: `SeatCheck`, one SQL statement, which also returns the two
  parts of `seatLedgerMismatches` and `seatsWithTwoTickets`, and logs one line with the show id
  if any of them is not 0.)
- Charged once: `chargedTwice`, `chargesWithoutTicketOrRefund` and `ticketsWithoutOneCharge`,
  found by comparing `bank.charges` and `bank.refunds` with `payments` and `tickets`. The two
  ledgers have no foreign keys between them, so the check compares them instead of trusting a link.
  (M3: `MoneyCheck`, one SQL statement over the bank's ledger and the tickets, which meet only where
  the bank's key equals a ticket's payment id. A net charge is a charge, not a void, with no bank
  refund. `chargedTwice` counts buyers with two or more net charges; `chargesWithoutTicketOrRefund`
  net charges whose key is no ticket's payment; `ticketsWithoutOneCharge` tickets without exactly
  one net charge at the price whose payer is the ticket's buyer. It also returns the charges,
  tickets and refunds it saw, and logs one line with the show id if a count is not 0.
  `MoneyCheckTests` makes each count non-zero with a ledger row planted past the payment code.
  Changed after M3's second review, for the reasons in 6.4: `chargedTwice` counted buyers whose net
  charges exceeded the price times their tickets, and the last count did not compare the payer.
  The page reports all three; Appendix A has a line for each.)
- Fair queue: `outOfOrderAdmissions`, recomputed from what the queue and the gate wrote rather than
  from the gate's own counter: buyers admitted after someone with a later place.

```sql
SELECT count(*) FROM (
  SELECT place,
         max(place) OVER (ORDER BY admission_seq
                          ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING) AS max_before
    FROM buyers
   WHERE show_id = :showId AND admission_seq IS NOT NULL) t
 WHERE place < max_before;
```

  Changed in M4: that statement counts only buyers who were admitted, so it cannot see a buyer who
  is passed over and never admitted. A mutation run showed it (`TASKS.md`, "Verified in M4"): a
  gate that let the second buyer in the queue in before the head, again and again, admitted places
  2, 3, 4 and so on in order, left place 1 waiting to the end, and passed a whole show with
  `outOfOrderAdmissions: 0`. The check now adds buyers never admitted whose place is earlier than
  that of a buyer admitted while they still waited (`ShowCheck.PASSED_OVER`). A buyer leaves the
  queue without an admission only when the bots stop or the show ends, so they waited through every
  admission made before that moment; the engine passes how many there were
  (`:admittedBeforeStop`), and the statement compares each never-admitted place with the largest
  place among them. The visitor, alone in the queue after the bots stop at 3:00 and admitted after
  bots that left, is not counted against them. In a fair queue the buyers admitted by then hold
  places 1 to n and both parts are 0; with that mutation the show reported 1 ("1 passed over") and
  its test failed. The engine logs the two parts apart. M5's `leave` must keep the first sentence
  true (found by M4's review): a visitor who leaves the queue while later places are still admitted
  would count as passed over, and the page would say the queue was out of order. Section 5 says
  `leave` ends the show, so stopping the bots at the leave, as the sell-out does, keeps
  `:admittedBeforeStop` right; a leave that lets the gate go on needs each buyer's own count of the
  admissions made before they left (a column written when they leave), compared in place of
  `:admittedBeforeStop`. Built in M5 the first way: an early end (`leave`, `replaced`, `quiet`) is set
  under the show's lock, the gate admits nobody after it, and the show then ends, so the admissions
  counted at the end are those made before the visitor left; and a crowd's buyer, who could leave
  while the gate went on, cannot leave (Section 5, "As built in M5"). `ApiContractTests` ends a show
  with `leave` and checks `outOfOrderAdmissions: 0`.

- `refunds`, `triedTakenSeats`, `races`, `paymentsRetried`, the estimate errors (fast-forwarded
  waits apart), the visitor's wait, `durationWallMs` and `durationShowMs` (doors open to the end
  of the sale), and the end reason.
- As built in M4 (`ShowCheck`): the estimate errors are `percentile_disc` (each a real error, no
  interpolation) over |first estimate - real wait| of the admitted buyers, by the fast-forward flag;
  `noEstimate` counts every buyer who joined the queue without an estimate, admitted or not (since
  M4's review, Section 5); the end of the sale is the moment the conductor stopped the bots (the
  seat counts it stops on are read whenever the gate may admit, and otherwise at the first look
  250 ms of show time or more after their last read, 6.2, so it can be up to that late after the
  last sale, and a look's gap more; corrected after M4's third review, where this said "at least
  every 250 ms"), or the show's end if they had not stopped. `ShowCheckTests` plants buyer
  rows past the queue's code to show that both parts of `outOfOrderAdmissions`, the estimate errors
  and `noEstimate` can be non-zero.

The browser never computes a published number. If a check finds a problem, the page says so in
the words of Appendix A, and the engine logs one line with the show id. Each published number
links to the test that shows it can be non-zero on a broken path.

### 6.7 Alternatives considered

- **Optimistic locking** (`@Version`, read then update): a retry loop for something one
  conditional update does in one round trip.
- **Pessimistic `SELECT ... FOR UPDATE` on seats**: holds a row lock across a read and a write;
  no gain over one conditional update. It is used on the payment row in `settle()`, where several
  paths must take turns.
- **Serializable isolation**: correct, but every conflict becomes an error to retry (SQLSTATE
  40001).
- **One owner thread per show, all in memory (LMAX style)**: simpler and faster, but crashes lose
  state without a journal, and the guarantees would rest on our own code instead of the database.
  It is used for the queue, where losing state on a crash costs only a replayed show.

## 7. Data model and where data lives

### PostgreSQL 18 in the container (engine schema `public`, bank schema `bank`)

| Table | Key columns | Rules |
|---|---|---|
| `shows` | `id`, `seed`, `settings_version`, `status`, `speed`, `doors_open_at_ms`, `ended_at_ms`, `end_reason`, `visitor_buyer_id`, `visitor_hash` | One row per show. `CHECK`s on status (`RUNNING`/`ENDED`), speed (1 or 8) and end reason; an ended show has its end time and reason. V6 (M4) adds the end reason `error` |
| `buyers` | `id`, `show_id`, `kind` (`VISITOR`/`BOT`/`LOAD`), `arrived_at_ms`, `place`, `admission_seq`, `admitted_at_ms`, `first_estimate_ms`, `estimate_basis`, `wait_overlapped_skip`, `outcome` | The queue's record; the live queue is in memory. Bot rows are inserted in batches. No token is stored. `UNIQUE (show_id, id)` (what seats and tickets refer to), `UNIQUE (show_id, place)`, `UNIQUE (show_id, admission_seq)`. As built in M4: the visitor's row is written when the show is created and gets its place when the doors open; a bot's row is written when it joins the queue, with its place and first estimate (a bot that never arrived has none); V6 gives `outcome` its `CHECK` (`ticket`, `sold_out`, `gave_up`, `turn_lost`, `hold_lost`, `stopped`, `left`), written for every buyer at the end, `ticket` from the tickets themselves |
| `seats` | `(show_id, seat_id)`, `best_rank`, `status` (`FREE`/`HELD`/`SOLD`), `hold_id`, `held_by`, `held_until_ms`, `hold_extensions`, `sold_to` | PK; `CHECK` on status; partial `UNIQUE (show_id, held_by) WHERE status = 'HELD'` (`seats_one_hold_per_buyer`). M2 added `UNIQUE (show_id, best_rank)`, so the best free seat is always one seat; `seats_fields_match_status` (6.5); and foreign keys `(show_id, held_by)` and `(show_id, sold_to)` to `buyers (show_id, id)`, so a seat can only name a buyer of its own show |
| `payments` | `id`, `show_id`, `buyer_id`, `hold_id`, `seat_id`, `amount_coins`, `status`, `staged`, `settled_by`, `attempts`, `created_at_wall_ms`, `next_check_at` (wall clock, ms); M3 added `timed_out` (for `recoveredFromTimeout`), `refund_reason` and `settled_at_wall_ms` (the ticket's purchase time), and after its second review `retry_found_charge` (V5, for `retryFoundCharge`) | Partial `UNIQUE (hold_id) WHERE status <> 'CANCELLED'` (`payments_one_live_per_hold`); index on `(status, next_check_at)`. M3 added `CHECK`s on status, `settled_by` and the reason, `payments_fields_match_status` (an open or cancelled payment names no path, reason or time; a settled one names its path and time; a refund its reason), `UNIQUE (id, show_id, buyer_id, seat_id)` (what a ticket refers to), and foreign keys to `buyers (show_id, id)` and `seats`; V5 `payments_retry_found_charge` (`retry_found_charge` is set exactly when a retry captured the payment) |
| `payment_events` | `event_id`, `payment_id`, `kind`, `received_at_ms` (show time) | PK `event_id` (callback dedupe); `kind` is `charge.succeeded` or `charge.refunded` |
| `tickets` | `id` (short code), `show_id`, `seat_id`, `buyer_id`, `payment_id`, `issued_at_ms` | `UNIQUE (show_id, seat_id)`, `UNIQUE (show_id, buyer_id)`, `UNIQUE (payment_id)`, named `tickets_one_per_seat`, `tickets_one_per_buyer` and `tickets_one_per_payment` (the sale step tells them apart by name). Changed in M2: the key is `(show_id, seat_id)`, and `id` is no key. The code is three random characters and the seat (`7Q4-F12`), so it is unique within its show because the seat is; as the table's key it could collide across shows and refuse a sale, and as a second unique index it would compete with `tickets_one_per_seat` to name a second ticket for a seat. Foreign keys to `seats` and to `buyers (show_id, id)`. M3 added `tickets_payment`, `(payment_id, show_id, buyer_id, seat_id)` to `payments`, so a ticket can only name a payment for its own show, buyer and seat. (M2's seat tests sell through stand-in payment rows, `CANCELLED` so that no other rule meets them.) |
| `refunds` | `id`, `payment_id`, `bank_refund_id`, `reason` | `UNIQUE (payment_id)`; `reason` is `hold_lost`, `seat_has_ticket` or `buyer_has_ticket`, copied from the payment |
| `idempotency_records` | `(scope, key)`, `method_path`, `request_hash`, `state` (`in_progress`/`retryable`/`done`), `claimed_until` (wall clock, ms), `resource_id`, `response_status`, `response_body`; M3 added `claim_token` | PK `(scope, key)`; a `CHECK` that a claimed row has its time and token and no answer, a retryable one none of them, and a done one its answer (Section 5) |
| `show_results` | `show_id`, `result` (jsonb), `checked_at` (Unix ms, the engine's wall clock) | One row per checked show; V6 (M4), with a foreign key to `shows` |
| `bank.charges` | `id`, `key`, `show_id`, `payer_ref`, `amount_coins`, `status` (`CHARGED`/`REFUNDED`/`VOIDED`), `created_at_wall_ms` | `UNIQUE (key)`. A `VOIDED` row is a tombstone that moved no money, with no show, payer or amount (a `CHECK`); index on `(payer_ref, show_id)` for the payer query |
| `bank.refunds` | `id`, `charge_id`, `created_at_wall_ms` | `UNIQUE (charge_id)` |
| `bank.outbox` | `event_id`, `charge_id`, `kind`, `refund_id`, `due_at` (wall clock, ms), `copies_sent` | Callbacks still to send; schedule in 6.4; a refund's event names its refund; `copies_sent` 0 to 2; a partial index on `due_at` for events still to send |

There are no foreign keys from `public` to `bank`. The bank is a separate party, so the end-of-show
check compares the two ledgers instead of trusting a link. Flyway owns the schema
(`engine/src/main/resources/db/migration`, and since M3 `db/bank` for Pretend Bank's schema, run by
the same Flyway in one history: `spring.flyway.locations`). Changed in M3: the bank's migration (V4)
lives in a location of its own because the checker-must-fail test runs `db/migration` into a
test-only schema, and a migration that creates the fixed schema `bank` would fail there the second
time. Spring Boot's native-image hints cover `db/migration` only, so the engine registers
`db/bank/**` itself. Pretend Bank reaches its tables through its own pool of 3 (D13), made from the
engine pool's URL and user; that pool, its transaction manager and its template are not Spring
beans, because a second `DataSource` or transaction manager bean would switch off Spring Boot's
configuration of the engine's own (read in Boot 4.2's classes: its pooled `DataSource` is
`@ConditionalOnMissingBean({DataSource, XADataSource})`, its transaction manager
`@ConditionalOnMissingBean(TransactionManager)`). A show's rows stay until the container sleeps.
`V2__shows_buyers_seats_tickets.sql` (M2) creates `shows`, `buyers`, `seats` and `tickets`;
`V3__payments.sql` and `db/bank/V4__pretend_bank.sql` (M3) the payment tables and the bank schema;
`V5__payments_retry_found_charge.sql` (M3's second review) adds one payment column and its `CHECK`;
`V6__outcomes_and_show_results.sql` (M4) the outcome `CHECK`, the end reason `error` and
`show_results`.
Every database starts empty (6.1, D6), so a migration never meets old rows, but later changes still
go into new migrations rather than edits of applied ones.

### Elsewhere

| Data | Where | Kept |
|---|---|---|
| Live queue, gate, show clocks, bot threads, counters, per-seat commit times, the shows the engine runs (`OpenShows`, M3) | Engine memory | Until the show ends; counters copied into `show_results` |
| Buyer-token key | Engine memory | Until the container stops |
| Awake intervals and the daily budget; wake log (requested, ready, stopped, reason, exit code, image, instance); show-less wakes per day | Durable Object SQLite | 90 days |
| Daily salt; per salted visitor hash: shows in the last hour, show time today | Durable Object SQLite (the salt is also cached in Worker memory for the day) | Salt 1 day; counts 2 days |
| Last show request time, engine state, the last engine report (the stats copy), where the object landed (`hostColo`) | Durable Object memory and storage | Until replaced |
| Show settings | `shared/show-settings.json` (repo), bundled into page and engine | In git |
| Start-up and load-test results, the recorded show | `results/*` (repo), written by CI | In git |

Nothing about a visitor is kept after their show except the hashed hourly and daily counts, and
the salt that makes them unlinkable is deleted after a day.

## 8. Bots, and how they are shown

- Each bot is a virtual thread running a buyer's script: arrive, wait in the queue, think (1 to
  4 s of show time), pick a seat, hold it, pay, done. Plans (arrival time, think time, seat
  preference, which payments are staged to time out) come from the show's seed.
- Bots call the same Spring services as the HTTP controllers, in-process (D16). They skip the
  internet path (browser, Worker, Durable Object, HTTP into the container). Their payments still
  go through the loopback HTTP call to Pretend Bank.
- Seat choice: front and centre preferred, with seeded randomness, from a snapshot of free seats
  about 1 s old (6.5). A failed hold makes the bot try the next best seat, at most 3 times; then it
  leaves.
- 8 in 100 bot payments are staged to time out; those bots retry with the same key after 1 to 3 s.
- Caps: 3,000 bots a show and 2 shows at once, so at most 6,000 bot threads. Database work is
  bounded by the gate (at most 40 choosing per show) and the engine's Hikari pool of 10
  connections. Pretend Bank has its own pool of 3 (D13), so the engine's work cannot starve it.
- Virtual threads run on a scheduler with explicit parallelism
  (`-Djdk.virtualThreadScheduler.parallelism=2`, set by the engine at start unless given), so on a
  fractional CPU one carrier stuck in native code cannot stall the bots and the gate together. M8b
  was to tune it and look for pinning with JFR's `jdk.VirtualThreadPinned` event in the JVM image;
  it was dropped on 2026-12-09, so 2 stays.
- On the page they are called "bots" (in the engineer view, "simulated buyers"). Every count comes
  from the server's state. A crowd graphic that cannot draw one dot per buyer says how many buyers a
  dot stands for. With reduced motion, only the numbers are shown.
- The engineer view shows the seed, the bots' rules and the note that their races are real: the
  seed fixes their plans, not which thread wins a race, so a seed does not replay a show exactly.

As built in M4 (`dev.seatrush.engine.bots`: `BotPlan`, `Bot`; every number from
`shared/show-settings.json`):

- Plans: each bot's own stream, split from the show's seed. The first 360 are in the waiting room
  at doors open; the other 2,640 arrive at show times spread evenly over the 60 s after the doors
  open (`bots.arrivalsOverMs`, a feel number for M11). Think time 1 to 4 s; staged payment 8 in 100;
  retry after 1 to 3 s, all of show time. `BotPlanTests` (since M4's third review) holds these on
  the shipped settings for three seeds: the same seed gives the same plans, each draw stays in its
  range and spreads across it, and a plan does not change with another's draws (in a show with
  nobody in the waiting room, whose first 360 bots draw an arrival time too, or with fewer bots).
- A bot's thread starts when it joins the queue, then waits for its admission (or for the show to
  stop its bots). Its first seat is at the position u squared of its snapshot (u from its plan, so
  the best seats far more often than the worst); after a failed hold it tries the next seat of the
  snapshot ranked after the one that failed (or the best one left), up to 3 attempts in all, then
  leaves (`gave_up`); an empty snapshot means `sold_out` for it. A payment answered `202` is retried
  with the same key after its pause, at most 5 times; a `hold_expired` ends its show (`hold_lost`).
- The snapshot is the free seats (a run-out hold counts) best first, read by the conductor at its
  first look 1 s of show time or more after its last read (`bots.snapshotEveryMs`), not by wall
  time: the bots act on show time, and while the visitor fast-forwards a map a wall-clock second old
  would be 8 s of their time stale. A look can come later than a tick after the last (6.1), so the
  reads can be a little more than 1 s apart: on the seeded show's three runs of 2026-12-06, at most
  1,047, 1,057 and 1,063 ms apart, and the bots picked from snapshots at most 1,026 ms old at speed
  1 and 1,027 ms at speed 8. (Corrected after M4's third review, which measured reads 1,048 ms apart
  and a snapshot 1,046 ms old where this said "at most 1 s of show time apart".)
- Counted for the visitor's view and the engineer view: bots' failed attempts at seats that were
  held when they read them (`botAttemptsOnHeldSeats`) and at the visitor's held seat
  (`botAttemptsOnYourSeat`), from the attempt's own read of the seat (6.3).
- On the seeded show of `TASKS.md` ("Verified in M4"), at 12 admissions a second with snapshots
  about a second old, the bots met few taken seats (45 to 52 failed attempts per show in four runs)
  and no race; so the engineer view's "at least {37} times two went for the same seat" will often
  read 0.

## 9. Start-up and cold start

### The image (`engine/Dockerfile`, linux/amd64)

- Built with the repository root as its context: `build_context: "."` in `wrangler.live.jsonc` (the
  default would be `engine/`, which has no `mvnw`, `.mvn/` or `shared/`). Every workflow builds
  through one script, `scripts/build-image.sh`, with that context and command (wrangler 4.171.0
  runs `docker build --load -t <tag> --platform linux/amd64 --provenance=false -f - <context>`,
  the Dockerfile on standard input). The root `.dockerignore` lets in only what the Dockerfile
  copies (`mvnw`, `pom.xml`, `.mvn/`, `shared/show-settings.json`, `engine/pom.xml`,
  `engine/src/main/`, `engine/entrypoint.sh`), so `.git`, `.private`, `.tools`, `node_modules` and
  `target` never reach a build.
- Base images, pinned by the digest of each tag's index, read from the registries' APIs on
  2026-12-09 (Step 2):
  - `ghcr.io/graalvm/native-image-community:25i6-25.0.5.1-ol10@sha256:821333cda14e1f820a6905960f2ff415c6c8ef9fa4ee0978e5b04083bbea0feb`
    (linux/amd64 `sha256:94d85263686595407a3de9902082d42559955a3d0d54544b01f4978545c9bbcf`;
    GraalVM Community for JDK 25.0.5.1 on Oracle Linux 10, created 2026-11-24; the plain `:25` tag
    was still 25.0.2, of 2026-01-20);
  - `postgres:18@sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328`
    (linux/amd64 `sha256:32f5fdbf4d27ebe0d4552313126a593400f40b21bff207e43617b2305838bce3`;
    PostgreSQL 18.7-1.pgdg13+5 on Debian 13, created 2026-11-24; the digest that CI's
    Testcontainers pulled in M7).
  A newer one: read the tag's index digest from the registry's API, and change it in the
  Dockerfile and here.
- Stage `native-build` (as built in Step 2): the builder installs `unzip` (without it the Maven
  Wrapper fetches Maven's `.tar.gz`, whose checksum is not the one it pins, and stops), fetches
  Maven through `./mvnw --version`, twice at most, with a `~/.curlrc` that gives the wrapper's curl
  up to 8 retries with backoff within 4 minutes and makes it show its error (the wrapper calls curl
  once, silently, and does not retry: that call failed at once in a31f1ad's and 6906d08's CI runs on
  2026-12-10, "curl: Failed to fetch", the second time through four tries 15 s apart), then runs
  `./mvnw -B -ntp -pl engine -Pnative -Dmaven.test.skip=true native:compile` with the root
  `pom.xml`, `.mvn/` (the wrapper, and `maven.config` with the Maven Central settings),
  `shared/show-settings.json` and the engine's `pom.xml` and `src/main/`. The whole image build
  (`scripts/build-image.sh`) took 245 to 295 s on the 4-CPU runner in Step 2's six CI runs of
  2026-12-09 and 2026-12-10, most of it this stage. The binary is built inside the Dockerfile so that the C
  library it links against is chosen in the same file as the runtime image. Found in M1: a goal
  given by prefix from the root also runs on the aggregator, hence `-pl engine`.
- Found by the native smoke test in Step 2, each fixed in the code: Tomcat's connector set its
  address by reflection (`setProperty("address")`, a `MissingReflectionRegistrationError` at start;
  now set on the protocol handler directly); and Flyway found no migration, since a native image
  cannot list a classpath folder (GraalVM 25 names it `resource:/10!/db/migration`), so the engine
  ran on an empty schema and `POST /shows` answered `500` (the migrations are now named one by one,
  `ListedMigrations`). The same commit as the Flyway fix gave the bodies of the bank's `RestClient`
  calls and `ResponseEntity<?>` answers `@RegisterReflectionForBinding`, as Section 14's row
  expected, so whether the image needed them was not seen.
- Stage `jvm`: not built. It was the fallback if native failed (D5), with M8b's measurement, which
  was dropped.
- Final stage (deployed), as built in Step 2: the official PostgreSQL 18 image (which includes
  `gosu`), `tini` from Debian, the binary and `entrypoint.sh`; 663 MiB in four of Step 2's CI runs
  (`docker image inspect`), and 581 MiB once (2717a7e), from the same Dockerfile and code as the
  next run's 663 MiB (d2125f8 changed only docs); the cause was not looked into. The data directory is
  `/var/lib/seatrush/postgres` (`PGDATA`; the base image declares `/var/lib/postgresql` a volume),
  made by `initdb` at build time, with the role `engine` (no superuser) owning the database
  `seatrush`; trust authentication, since only processes in the container reach 127.0.0.1.
  PostgreSQL listens on 127.0.0.1 only, with `max_connections` 20, `shared_buffers` 64 MB,
  `dynamic_shared_memory_type=mmap` (so it does not depend on the size of `/dev/shm` in
  Cloudflare's VM) and `synchronous_commit=off` (D6). The engine runs as the user `engine` with
  `-Xmx384m` (`ENGINE_HEAP`). `STOPSIGNAL SIGTERM` replaces the base image's `SIGINT`, so that
  `docker stop` sends what the container gets on Cloudflare, where the Durable Object stops it with
  `signal(15)` (below, "Waking and stopping").
- Processes: `tini` is PID 1; it reaps zombies and passes signals on. It runs `entrypoint.sh`,
  which starts PostgreSQL as the `postgres` user through `gosu` (PostgreSQL refuses to run as
  root; `pg_ctl -w` returns once it accepts connections), then starts the engine with an explicit
  heap and waits on it. On `SIGTERM` the script stops the engine first, then PostgreSQL
  (`pg_ctl stop -m fast`). If the engine exits by itself, the script stops PostgreSQL and exits
  with the engine's code, so the container stops and `monitor()` reports it.
- What M9 reads of the container (added in Step 2): sessions see no container log on Cloudflare,
  so before starting the engine the script records the first-wake checks (PID 1's name, the user
  PostgreSQL runs as, the size of `/dev/shm` and the two settings above) in
  `SEATRUSH_CONTAINER_CHECKS`, and the engine report carries them in `stats.runtime.container`,
  with the cgroup's `memory.peak` and CPU time and `/proc/meminfo`'s total and available memory,
  read at each report, and `stats.runtime.firstApiRequestFrom`: the remote address of the first
  API request, shown only if it is a private, loopback or link-local one (else "a public address
  (not shown)"). The Worker's `/engine/stats` passes the report's `stats` on.
- Flyway migrates the empty schema at start-up, from the list in `ListedMigrations`. The plan was to
  bake the schema in at build time if M8b measured more than 300 ms for that; M8b was dropped, and
  the wake times that M9 records include it.
- Engine settings, as built: the readiness probe on, quiet logging (Section 11), `RestClient`
  timeouts, the engine's Hikari pool of 10 and the bank's of 3, the virtual-thread parallelism
  (Section 8). Planned but not set (found 2026-12-10): `spring.threads.virtual.enabled=true`, which
  would run Tomcat's requests on virtual threads, and `spring.main.keep-alive=true`, which only that
  needs. M8b was to decide them with its measurements and was dropped, so both connectors run
  requests on Tomcat's own thread pools, as in every test and in the image's smoke test. Boot 4.2 turns the
  liveness and readiness groups on by itself: M1's `/actuator/health` already listed both, and
  `/actuator/health/readiness` answered `200`, with no setting.

### Ports (D37)

| Port | Bound to | Serves | Anything else |
|---|---|---|---|
| 8080 | all interfaces | `/api/v1/**` | `404` |
| 8081 | all interfaces | The management server: `/actuator/health` (no details; its liveness and readiness groups included) and `/actuator/engine` | not exposed |
| 8090 | `127.0.0.1` | Pretend Bank (`/bank/**`) and its callback route | `404` |

A filter checks each request's local port against this table. Tests check that `/bank/*` and
`/actuator/*` answer `404` on 8080, and `/api/*` answers `404` on 8081 and 8090. Nothing depends
on the address the traffic comes from. The engine logs the remote address of its first API request
once per start, and M9 records what it is.

Found in M1's review: Boot also serves an endpoint links page at `/actuator` on 8081; it is off
(`management.endpoints.web.discovery.enabled=false`), and a test checks its `404`. Spring's
`/error` route answered on every port (`200` with status 999 on 8081, `500` on 8080); since M3's
port filter it answers `404` on 8080 and 8090, and since M5 on 8081 too (the management server's
own filter, below), which `ManagementPortTests` checks.
`ShippedSettingsTests` checks the port numbers as shipped, since the HTTP tests run on random
ports.

As built in M3 (`dev.seatrush.engine.web`):

- The bank's connector is a second Tomcat connector added by a `WebServerFactoryCustomizer`, bound
  to `127.0.0.1` in the code (not a setting), on `seatrush.pretend-bank.port` (8090 as shipped, 0
  in the tests that start the web server, so contexts never meet on 8090). It serves the same
  application as the API port. The management server is a server of its own, which this
  customizer and the filter never meet; it serves only what its exposure allows (a test checks the
  bank and API routes answer `404` there). The second connector gets Tomcat's own defaults (200
  threads), not Boot's `server.tomcat.*` settings. M8b was to size it (the staged answer holds one
  of its threads for 6 s) and was dropped on 2026-12-09, so the defaults stay; M5 had left it, since
  nothing it measured needed it.
- The filter (`LocalPortFilter`, first in the chain) decides by the port the request came in on:
  the bank's connector's port allows `/bank/**` and `/callbacks/pretend-bank`, any other port
  `/api/v1/**`. It checks the path Tomcat routes, and refuses any request whose raw path differs
  from it (encoded characters, `..`, `;`, doubled slashes), so a raw path can never pass as one
  route and reach another. Its `404` is a small problem body of its own; error dispatches of allowed
  routes are not filtered.
- Checked live on the shipped bank port (TASKS.md, "Verified in M3"): `netstat` showed 8090
  listening on `127.0.0.1` only, and connections to `[::1]` and to the machine's other addresses
  were refused while the API port accepted them.

The engine report, `GET /actuator/engine` on 8081: `{ apiVersion, runningShows, idleForMs,
showRanSinceStart, shows: [{ showId, visitor, runningForMs }], endedShows: [{ showId, visitor,
ranForMs, endedForMs }], stats }`. `idleForMs` is the time since the last show ended, or since start
if none has run, and 0 while one runs. It is a duration, so the Durable Object's clock and the
container's never need to agree. `endedShows` (added after M6's review) lists the shows that ended in
the last 10 minutes, how long each ran (creation to end) and how long ago it ended, so the Durable
Object ends each visitor's show time when the show ended. Before it, the object knew only that a
show was no longer listed, and ended it at that report, up to its alarm's minute late: in the review's
dev run, 13.0 s more show time than the engine's end. Ten minutes is longer than the object goes
without a report while the engine runs (its alarm reads one every minute, and three failures in a row
stop the engine). A show that ends while a report is made can be in both lists; it has ended.

As built in M5 (`dev.seatrush.engine.report.EngineReportEndpoint`, an actuator endpoint exposed with
health and nothing else):

- `apiVersion` is the number 1. `runningShows` counts every show until its end-of-show check is done,
  so the end's own work (the wait for payments, the check) counts as running; `idleForMs` is 0 while
  any runs. `visitor` is the show's `X-Visitor` hash (null for a crowd show), which the Durable Object
  needs for each visitor's show time today; the report is read on the management port only, and the
  hash is never logged. `runningForMs` is wall time since the show was created.
- `stats`, since the engine started: `uptimeMs`, `showsStarted`, `showsEnded`, `buyers` (who joined a
  queue), `secondTicketsRefused`, `seatRequests` and `seatRequestP95Ms` (every hold, the visitor's and
  the bots', from the call into the seat service to its answer, in buckets of 1 ms, the percentile
  being its bucket's upper edge: Appendix A's "95 in 100 seat requests answered within {12} ms,
  measured inside the server"), and `runtime` (`processors`, `parallelism`, `maxHeapMiB`,
  `collectors`, as in the start-up line, for the engineer view's "Java sees {1} processor").
- Nothing else answers on 8081: a filter of the management server's own context
  (`dev.seatrush.management.ManagementPortRoutes`, listed in
  `META-INF/spring/...ManagementContextConfiguration.imports`) answers `404` for every path but
  `/actuator/health`, its groups and `/actuator/engine`, Spring's `/error` route included, which
  answered `200` with status 999 there until M5 (M1's review). It lives outside
  `dev.seatrush.engine` because `@ManagementContextConfiguration` is a `@Configuration`, and the
  engine's component scan would also have put its filter on the API's server.
- The engine logs the first API request's remote address once per start (`ApiGuardFilter`). On the
  dev engine here it was `0:0:0:0:0:0:0:1`, `scripts/play.mjs` reaching `localhost` over IPv6; M9
  records the platform's.

### Waking and stopping (the Durable Object)

- Only `POST /wake` and `POST /shows` start the container (D22). Readiness is a `200` from the
  management port; each wake's duration is stored.
- `setInactivityTimeout(300_000)` is called after every start and again in the Durable Object's
  constructor, because a deploy or restart clears it. The constructor also calls `monitor()` again
  if a container is running.
- `monitor()` is started after `start()`. When it settles, the Durable Object closes the awake
  interval, records the exit code or error and returns to asleep, so a crash or an out-of-memory
  kill never leaves a stale "ready".
- The alarm runs every 2 s while waking, every 60 s while awake, and at the exact time a stop falls
  due. Its body sits in `try`/`finally`, and while a container is running the `finally` always sets
  the next alarm, whatever the body threw. Asleep, no alarm is needed. Each run:
  1. updates the open awake interval and checks the budget (D24);
  2. reads the engine report, which refreshes the stats copy, each visitor's show time today and
     whether any show has run since the wake;
  3. stops the container when any of these holds: no show is running and the engine has been
     idle 5 min (2 min if no show has run since the wake); no request for a show for 10 min,
     whatever the report says; three failed reports in a row (the alarm's own reads, a minute
     apart: a failed refresh of the stats copy is not one of them, see the stats copy below); 3 h
     awake today; a drain that is over. After a failed report the next read comes a minute after
     it, whatever the stats copy projects: the times worked out from the last good report (its
     idle stop, a drain's grace) wait for a good one, and so does the 45-minute drain's start,
     which every request begins as well. Only a stop that needs no report (3 h, the 10-minute
     rule, a drain's 30 minutes) comes sooner, and it is recorded under its own rule, not as failed
     reports. An alarm that runs less than a minute after a failed report, whatever set it, reads
     no report: it decides those stops alone, and the next alarm is the minute's. Added after M6's
     fourth review: a failed report leaves the copy as it was, so once a time it projected had
     passed, every alarm after a failed read ran a second after the one before, and three failed
     reads a second apart stopped the engine under a show made since the copy's report (`201`,
     then `404`; the review's tests read at T0 + 120, 121 and 122 s, and at 310, 311 and 312 s).
     Added after M6's fifth review: a stop that needs no report can be put off before the alarm
     planned for it runs (a Join puts off the 10-minute rule; 00:00 UTC cancels the 3 h stop), and
     that alarm read a report all the same, which counted, a second after the failed one, so three
     failed reads took 61 s and stopped the engine under a show made in between (`201`, then
     `404`; the review's test read at T0 + 604, 605 and 665 s).
  4. takes nothing about idleness (the first rule and a drain's end) from a report that a
     `POST /shows` overlapped: one on its way to the engine when the report is asked for, or one
     that starts or ends before the decision. Added after M6's review. The input gate is open while
     the object waits for the container, so a Join and the alarm interleave; the engine lists a show
     only once it has made it (its rows first, then its place in memory), and a report answered just
     before that says no show runs. Acting on it stopped the engine under a show it had just made:
     the visitor got `201`, then `404 show_not_found`, against "no show is cut short by a drain" and
     D23. The object counts such requests in memory (no request outlives the instance), and a Join
     counts itself, after checking for a stop and a drain once more, with nothing in between that
     the alarm could run in. A report asked for later lists the show. The alarm then looks again
     a second later. The stops that do not rest on the report's idleness (the budget, the 10-minute
     rule, three failed reports, a drain's 30 minutes) are not put off.
  5. decides on the wake as it is after its awaits (the readiness probe while waking; `inspect()`
     and the report once ready), at the time it is then, or not at all if its container exited
     meanwhile. Added after M6's second review: the alarm decided on the wake row and the time it had
     read before them. A wake that a Join's probe found ready meanwhile was stopped as not ready
     (`201`, then `404`, as in item 4); and a stop decided after the container exited (the 90 s on
     the old row, or the 10-minute rule, which counted from the wake's start once the exit had
     cleared the wake's last show request) left a stop with no wake, so every Join got `503
     engine_restarting` while `/status` said asleep. A wake that is ready by then is judged by the
     rules for a ready engine, at the next alarm, which reads a report. Every other await in the
     object follows the same rule: a report read after its container exited writes nothing (it
     re-opened the visitor shows that the exit had ended), and a drain is begun only on a wake whose
     container still runs (one begun from a forwarded request's answer or `inspect()` after the exit
     outlived the wake and refused every Join while the engine slept).
- Every request repeats the budget and uptime checks and, if the container is running and
  `getAlarm()` returns null, sets the alarm again. The guards therefore hold even if the alarm
  stops for good after 6 failed retries.
- Draining: after 45 min of continuous uptime, after a deploy changes the image
  (`ctx.container.inspect()` shows an image other than `ctx.container.images.engine`), or when the
  engine answers another API version, the Durable Object takes no new shows on this container
  (`503 engine_restarting`). It stops the container once no show has run for 3 minutes, or 30 min
  later at the latest, so no show is cut short by a drain. The next request starts a fresh
  container. The grace was added after M6's review: the drain stopped the container at the first
  alarm whose report showed no show running, and an ended show's result lives only as long as the
  container, so an alarm between a show's end and the page's next poll lost the result (`404`). It
  was a minute (the engine takes a visible page silent for 60 s as gone, D21) until M6's second
  review pointed out D21's other case: a page that said it was hidden does not poll until it is
  shown, and the engine waits for it up to its pause left, at most 3 minutes (D19), so a page hidden
  when its show ended and back after more than a minute lost its result during a drain. 3 minutes
  covers both cases; outside a drain the page has 5 (D23). `host-rules.test.ts` checks the grace
  against `shared/show-settings.json` (`timers.awayLimitMs`, `limits.quietAfterWallMs`). The alarm
  runs when the grace ends.
- Stopping: `ctx.container.signal(15)`, then `destroy()` if it is still running 10 s later.
- The stats copy: `GET /engine/stats` is answered from the last engine report. It is refreshed at
  most every 5 s, and only while some show has had a request in the last minute. Stats requests
  never count as show traffic. As built after M6's third review: one refresh at a time, which a
  stats request that comes meanwhile waits for (five engineer views polling at once read five
  reports); no refresh begins within 5 s of one that failed (while reports fail the copy does not
  get newer, so every poll read again); and a failed refresh changes nothing and logs nothing. It
  had counted as one of the alarm's three failed reports in a row, so with the engineer view open (a
  poll every 5 s while a show runs) two failed polls and one failed alarm report stopped the engine
  under running shows (`201`, then `404`), where the rule allows about three minutes without a
  report. A good report, whoever read it, still starts that count again: the engine did report.
- As built in M6 (`worker/src/engine-host.ts`, `host-rules.ts`, `host-store.ts`): the rules above
  are pure functions over what the object's SQLite holds (each wake's start, ready, end and
  last-seen times, the visitors' shows, the day's salt, and a few values about the current wake), so
  every request and every alarm works them out again. Two cases the design left open: a container
  this object has no open wake for (it should not happen) is counted from when it is found; and a
  container gone with no `monitor()` call (the object was evicted or redeployed meanwhile) ends its
  interval when it was last seen plus at most 5 min, the inactivity timeout. A request writes "last
  seen" at most every 5 s, and each alarm writes it. While stopping, the alarm runs every 2 s until
  `destroy()` at 10 s. In local development the HTTP transport keeps its belief that the engine runs
  in SQLite as well, because workerd evicts idle objects, and believes it only while the open wake
  was seen within the inactivity timeout (Section 13).
- Each visitor's shows, as fixed after M6's review. A show runs from the `201`'s arrival to the
  engine's end of it (`endedShows`); a show the object never counted is added from the report's own
  times; an engine that lists no ended shows (an old container during a deploy) has a show ended at
  the first report that no longer lists it, as before. A report's times are durations back from when
  the engine answered, so the end it gives (its arrival less `endedForMs`) is late by the time the
  answer took to arrive, milliseconds as a rule and at most the management port's 5 s; a later report
  whose answer came back sooner moves it earlier, but never below the time the object knows the show
  ran (the `Retry-After` bullet below). An end is final once no later report can move it: a show
  still open that a report no longer lists; an ended show that a report asked after its end no
  longer lists, when the engine lists ended shows (it lists every show that ended in its last 10
  minutes, so it has forgotten this one, or the report is another container's); and every show when
  its container exits (no report of that container is read after the exit). (Changed after M6's
  sixth review: a report answered before such an end but read after it moved it earlier, and in
  development so did the next wake's report, since the engine runs on through a stop the object
  believes in.) A report does not end a show the object
  counted at or after the moment it asked for that report, which may predate the show. A `201` read
  after its container exited (a crash, or a stop the engine finished the request through: Spring
  Boot 4.2 shuts down gracefully by default) counts as a show of that hour, ended with its container:
  it was left running for good, and its visitor's show time grew with the clock until another wake's
  first report. A readiness answer that arrives after the wake was stopped for its 90 s does not mark
  it ready or count it as a measured wake.
- Joins whose answer was lost, as fixed after M6's third review. A `POST /shows` that got no answer
  (the connection broke, or the 30 s ran out) or a `201` whose show id could not be read may have
  made a show the object never counted, and until a report listed it the visitor's next Join could
  make an 11th show in the hour. Such a request now goes on counting as a show of the visitor's hour
  and day, running since it was forwarded (in memory, by key, as a Join on its way), until the
  object knows: a report asked after the loss, which lists the show (running, or among the ended
  shows of the last 10 minutes) if the engine made it, and the show is then counted from the report;
  a `201` for its key (the replay to a retry, counted now, Section 4); or its container's exit (a
  show it made ended with the container, and its visitor never got it; a `201` that did arrive
  counts, as above). Accepted: a lost request that made no show keeps the limit stricter by one until
  the next report, about a minute while awake; a restarted object forgets lost requests, and a show
  that the engine was still making when the object stopped waiting for its answer (the 30 s ran out,
  or the connection broke first) may be missing from the first report asked after the loss, so in
  those two rare cases the hour misses that show until a later report lists it; and
  a retry with the lost request's own key after a report has counted its show is refused by the
  limit, since the object cannot tell which counted show is that key's (`TASKS.md`, "Found in M6").
  Also accepted, since M6's second review: a report read while a Join is on its way may already
  list that Join's show, which the object then counts from the report while the Join still counts
  itself, so until its `201` is read (or, if its answer is lost, until the next report) the
  visitor's hour counts that show twice, and another Join of theirs may be refused at 9 shows:
  stricter by one, never looser (a test since M6's fourth review). The visitor's day counts that
  show's time twice meanwhile too, from the report's start and as a Join on its way since it was
  forwarded: stricter by that time, seconds as a rule (a Join is answered within 30 s; a lost one
  until the next report). The day is also stricter, for up to about a minute, while a show the
  engine has ended still counts as running: the object learns a show's end from the alarm's next
  report, so a visitor near their 30 minutes who finishes a show and taps Play again before it can
  be refused, and a Join after it is let through (both described since M6's fifth review; the
  refusal's `Retry-After` below says when to try again). And it is stricter by up to about a minute
  when a report answered before a show's end is read after the report that ended it (the alarm's
  report and a refresh of the stats copy can arrive in either order): the show counts as running
  again until the next report, which ends it again (an engine that lists no ended shows has it ended
  then, about a minute late, for good; described since M6's sixth review). In these two cases, if
  the container exits before that next report, the exit ends the show there and that end is final,
  so the day stays stricter, by up to about a minute, until 00:00 UTC (described since M6's seventh
  review).
- A refusal's `Retry-After` is the earliest the refusal may end (changed after M6's fourth review).
  With the counted shows alone at the limit, it is when the oldest of them leaves the hour. For the
  day it is 00:00 UTC once the show time no report can take back uses up the 30 minutes: each show up
  to the latest moment the object knows it ran, taken from the asking of reports, never from an
  answer's arrival (the engine answered some time after it was asked, and gave its times as
  durations back from then). A show a report listed running ran until that report was asked for; one
  a report listed as ended ran until that asking less the time since its end, since it ended no
  sooner; and a final end (above) counts in full. When Joins not counted yet (on their way, or lost)
  tip the count, or a show's time after the moment the object knows it ran does, the object learns
  within about a minute (a report the alarm asks for, a minute apart while awake; a Join on its way
  is answered within 30 s) whether they made shows and when the show ended, so it is a minute at
  most (for the hour, sooner if a counted show leaves it first; for the day, 00:00 UTC if sooner),
  and the day's `reopensAt` is that same time. A retry then is let through, or told the counted
  shows' time, but for one corner: an ended show is known to run until a little before its counted
  end, by up to the round trip of the report that gave the end (milliseconds as a rule, at most 5 s),
  so a visitor whose count passes 30 minutes by less than that is told a minute at each try until
  that end is final: about 10 minutes after it while the engine runs, or at the container's exit,
  which the idle stop brings 5 minutes after the last show if no other runs. It gave the counted
  shows' time even then: up to an hour, or until 00:00 UTC, for a refusal that a lost Join that made
  no show kept for about a minute. Changed again after M6's fifth review: the day's 00:00 UTC rested
  on the show time counted up to now, which counts a show the engine has ended as running until the
  next report, so a visitor who finished a show near their 30 minutes and tapped Play again before
  that report was told 00:00 UTC, and a Join after it got `201`. Changed again after M6's sixth
  review: an ended show counted in full, though a report whose answer came back sooner can move its
  end earlier, and a show first learned from the ended list was marked as known to run until that
  answer's arrival, after its end, which counted once a stale report re-opened the show; in both, a
  visitor told 00:00 UTC was let through at the next report. The minute corner above is the cost of
  that fix; without an ended show's end made final (forgotten by the engine, or at the exit) it
  would last until 00:00 UTC.

### What the visitor sees meanwhile

- The first screen and the engineer view come from the Worker at once. They need no engine.
- The early wake starts while a visitor from the portfolio reads the first screen (D22). If the
  engine is ready before the tap, nobody hears about it.
- If it is not ready at the tap, the waiting room says "Waking up the ticket server…" with a real
  elapsed counter, why it sleeps, the typical wake time and the five promises. The typical time is
  the median of the last 20 wakes in the Durable Object, shown with the date of the latest. With no
  measurement yet, that sentence is left out.
- The moment it is ready, the page says "Ready." and the countdown starts.
- After 20 s: "Still waking. That's slower than usual." After 60 s: "The ticket server didn't wake
  up." with Try again, See how it works and Watch a recorded show.
- Budget used: the "box office closed" screen, with the time it opens again (00:00 UTC, shown in
  the visitor's local time), See how it works and Watch a recorded show.
- Server full, or restarting: the page says so, tries again by itself after the `Retry-After`
  time, and offers the recording meanwhile.
- If the engine restarts mid-show (`show_not_found`): "The ticket server hit a problem and stopped
  this show." with Play again.
- The recorded show (`results/replays/`, from a live run in M14, with its date) plays through the
  same screens under a banner that says it is a recording. Until a recording exists, the option is
  hidden.

### Targets (to be measured, not facts)

- Median wake (start call to ready) at most 5 s on the chosen instance. Above 10 s, M9 tries a
  larger instance and records the numbers.
- The first deploy may take several minutes before the container is available.

## 10. Cost bounds on Workers Paid

Prices are Cloudflare's, as of 13 Nov 2026 and checked again on 3 Dec 2026 (Section 16). Usage
within the included amounts costs nothing beyond the $5 plan; past them it is billed, not refused.

### The guards

| Guard | Setting | Where |
|---|---|---|
| One container | One constant Durable Object name, made by one function with the location hint (D2, D35) | Worker, with a unit test |
| Instance size | `basic`: 1/4 vCPU, 1 GiB, 4 GB disk (D4) | `ctx.container.start()` |
| Sleep when idle | The engine reports running shows; stop 5 min after the last show ended, 2 min after a wake with no show, and after 10 min with no show request whatever the report says. Status and stats requests never count. Platform `setInactivityTimeout` 5 min as the last layer (D23) | Durable Object |
| The alarm itself | `try`/`finally` always sets the next alarm; every request re-arms a missing one; the budget and uptime are worked out from stored intervals on every request; `monitor()` records exits | Durable Object |
| Continuous uptime | After 45 min, drain: no new shows, stop 3 min after the last show ended, 30 min later at the latest. With the 45-minute daily budget, only a wake that crosses 00:00 UTC gets this far | Durable Object |
| Daily awake budget | 45 min per UTC day: no new wakes or shows from 40 min; at 45 min the container stops, whatever is running (D24; about 3 h until 2026-12-09) | Durable Object SQLite |
| Stray wakes | Early wake only when framed by the portfolio or after a tap; a wake with no show stops after 2 min; at most 20 such wakes a day, though about 20 such wakes of 2 min already use the 40 minutes that close the box office (D22) | Game, Durable Object |
| Work per show | Bots stop by 3:00; show ceiling 30 min; at most 2 shows at once; one running show per visitor (D15, D21) | Engine |
| Visitor limits | 10 shows an hour and 30 min of shows a day per visitor (exact, Durable Object, but for the rare cases accepted in Section 9, "Joins whose answer was lost": stricter by one while a Join on its way is counted twice, or while a lost Join that made no show waits for the next report; looser in two rarer cases, until a later report lists the show; and the day's count is stricter, for seconds to about a minute, while that Join counts its show's time twice, while a show the engine has ended counts as running until the next report, and while a stale report re-opens an ended show until the next one (with an engine that lists no ended shows, by up to about a minute for good; in these two cases, until 00:00 UTC if the container exits before the next report); a show's end, from a report, is late by the answer's time, milliseconds as a rule); burst limits below (approximate) | Durable Object, Worker |
| No outbound internet | `enableInternet: false` | `start()` |
| Worker CPU | `limits.cpu_ms: 100` per invocation, set in M6 from measured use (Section 13) | `wrangler.live.jsonc` |
| Quiet logs | Invocation logs off; one line per wake, stop and show end; no per-request lines | Engine, Worker |
| Load tests | Run on GitHub runners; never against the live site without approval (D34) | Process |
| Account alerts and blocks | Blocking spending limits of $0.01 a month on Workers and on Durable Objects, and a $1 budget alert for the account, which the owner sets in the dashboard before the first deploy (decided 2026-12-09; no session can see them) | Owner |

Rate Limiting binding (approximate, counted per Cloudflare location; periods of 10 or 60 s), keyed
by the salted visitor hash and checked in the Worker, so a limited request never reaches the
Durable Object (the day's salt comes from it once per isolate):

- all `/api/v1` requests: 240 per 60 s per visitor (one show polls about 60 times a minute, and an
  open engineer view adds about 12);
- `POST /wake` and `POST /shows`: 5 per 60 s per visitor, and 60 per 60 s for everyone together.

### What the guards do not bound: request floods

- Every request to `/api/v1/*` runs the Worker and is billed, including the ones the Worker
  refuses: the Rate Limiting binding runs inside the Worker. Static assets are free and unlimited.
- `workers.dev` is not a zone the owner controls, so no WAF or rate-limiting rule can sit in front
  of the Worker.
- A flood of 1,000 requests a second for one day is 86.4 million Worker requests: about $22.92
  past the 10 million included ($0.30 a million). Requests the limiter lets through also cost
  Durable Object requests ($0.15 a million past 1 million). The portfolio's own `/api/*` has the
  same exposure.
- Spend limits cover Workers and Durable Objects (not Containers). Each can block or only alert,
  and a block applies to the whole account for the billing period. Reporting lags, so spend can
  pass a limit before the block takes effect.
- The owner chose on 2026-12-09 (`TASKS.md`, "Owner decisions in force"), since nothing
  may be spent past the $5 plan: blocking spend limits on Workers and on Durable Objects at the
  smallest amount Cloudflare accepts, $0.01 a month each (they count only use past the included
  amounts), and a $1 budget alert for the whole account, since spend limits do not cover
  Containers. A Workers block stops every Worker on the account, the portfolio included, until the
  next billing period or a change of the limit (static assets still serve); a Durable Objects
  block refuses new requests to every Durable Object. Not chosen: limits at a catastrophe level
  such as $25, a separate Cloudflare account, or alerts only.
- Whichever is chosen, a game makes few requests (polls once a second), the Worker answers every
  refusal itself, and the Durable Object answers status and stats from memory.

### Monthly cost, beyond the $5 plan

Unit prices past the included amounts: memory $0.0000025 per GiB-second, CPU $0.000020 per
vCPU-second (active use only), disk $0.00000007 per GB-second. Included each month: 25 GiB-hours,
375 vCPU-minutes, 200 GB-hours.

One awake hour of `basic`:

- memory 1 GiB x 3,600 s x $0.0000025 = $0.0090;
- disk 4 GB x 3,600 s x $0.00000007 = $0.0010;
- CPU at full quota, 0.25 vCPU x 3,600 s x $0.000020 = $0.0180; if the CPU is mostly idle (10% of
  the quota), $0.0018. Shows with 3,000 bots and PostgreSQL are expected to hold the CPU near its
  quota, so worst cases use full quota. M9 and M14 measure the real figure.

Memory covers the first 25 awake hours, disk the first 50, CPU the first 25 at full quota (250 at
10%). After that, an awake hour costs about $0.010 with the CPU idle and $0.028 at full quota.

| Month | Awake hours | CPU mostly idle (10%) | CPU at full quota |
|---|---|---|---|
| Light: 100 wakes of about 7 min (2 min play + 5 min idle) | 12 | $0.00 | $0.00 |
| Busy: 600 wakes | 70 | about $0.43 | about $1.24 |
| Budget used every day (45 min, plus up to 70 s of stop lag, x 31) | 23.9 | $0.00 | $0.00 |
| Every guard fails, awake all month | 730 | about $7.89 | about $19.72 |

- Since 2026-12-09 the daily budget is 45 minutes (D24), so a month has at most 85,870 awake
  seconds (2,770 a day, 31 days), 23.9 hours: 23.9 GiB-hours of memory of the 25 included, 357.8
  vCPU-minutes at full quota of the 375, and 95.4 GB-hours of disk of the 200. The busy row above
  can no longer happen: the budget closes the box office first. (With the 3 h budget, the row for
  a budget used every day was 93.6 hours: about $0.66 with the CPU idle and $1.90 at full quota.)
- Each instance size gets the daily budget that keeps the worst month at that budget, with CPU at
  full quota, inside the included amounts (under $2 until 2026-12-09): `basic` 45 minutes. A
  larger size needs a smaller budget, and memory binds first: `standard-1`'s 4 GiB use up the
  25 GiB-hours in 6.25 hours, about 12 minutes a day less the stop lag. So `basic` is the only
  size; if it runs short, that is recorded and the owner decides. A custom size, if `start()`
  accepts one, is worked out the same way before it is used. Changing size means changing the
  budget in the same commit.
- These figures assume no other app on the account uses Containers, since the included amounts
  are shared. M9 checks that with `wrangler containers list`.
- Durable Object duration is billed at 128 MB while the object is active or waiting on I/O, which
  includes a pending `monitor()` (up to 15 minutes at a time), so it follows the container's awake
  time: about 10,700 GB-s a month at the 45-minute budget (85,870 s x 0.125 GB; about 42,000 with
  the 3 h budget), 328,500 GB-s awake all month. 400,000 GB-s are included for the whole account,
  so this fits unless other apps use Durable Object duration. Past
  it, $12.50 per million GB-s: at most about $4.11 even awake all month. M9 checks the account's
  other Durable Object use.
- Requests: a game makes about 90 API requests (polls once a second for about 75 s, status checks
  and actions), each a Worker request and a Durable Object request, and the alarm adds about 60
  Durable Object requests per awake hour. 10 million Worker requests and 1 million Durable Object
  requests are included, so about 11,000 games a month cost nothing extra; past that, $0.30 per
  million Worker requests and $0.15 per million Durable Object requests. Each `setAlarm()` is one
  SQLite row written, far inside the 50 million included.
- Container egress: 1 TB a month is included in North America and Europe and 500 GB elsewhere; a
  game moves well under 1 MB. Negligible.
- Registry storage: each deploy pushes a new image of several hundred MB. The pricing page states
  no price or limit for it; `deploy.yml` deletes all but the two newest engine images after a
  successful deploy, and M9 records the account's image list.
- Logs: 50 GB of ingestion is included across products; with invocation logs off and quiet
  logging, usage stays far below it.
- GitHub Actions: free on standard runners in a public repo.
- The Rate Limiting binding's price is not stated anywhere found. M14 checks the billing page after
  the first week.

## 11. Security and privacy

### Headers (D27)

`game/public/_headers` is generated at build time from one template, so production can only ever
list the portfolio. Production values:

```
/*
  Content-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self'; connect-src 'self'; frame-ancestors 'self' https://portfolio.doctorwilddoctorwild.workers.dev; base-uri 'none'; form-action 'none'; object-src 'none'
  Referrer-Policy: strict-origin-when-cross-origin
  X-Content-Type-Options: nosniff
  Permissions-Policy: camera=(), microphone=(), geolocation=(), payment=()

/assets/*
  Cache-Control: public, max-age=31536000, immutable
```

- No `X-Frame-Options`: it would block the portfolio's frame.
- `style-src` starts without `'unsafe-inline'` (a React demo in the same portfolio needed it for
  style attributes). If M10 finds a CSP violation that only inline styles can fix, it is added for
  styles only, never for scripts.
- A test asserts that the production `frame-ancestors` is exactly `'self'` plus the portfolio
  origin. A dev-only build adds `http://localhost:5174` for the local cross-origin frame check.
- API responses from the Worker add `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`
  and `Cross-Origin-Resource-Policy: same-origin`.

### Requests

- No CORS headers on any route (D26). `OPTIONS` gets `405`. A `POST` whose `Origin` is not the
  Worker's own origin gets `403 forbidden_origin`. The portfolio's sandbox includes
  `allow-same-origin`, so the framed game keeps its own origin and passes.
- The Worker forwards only the paths in Section 5, rejects bodies over 2 KB and non-JSON `POST`s,
  and answers every refusal itself. Refusals for method, path, size and `Origin` come before any
  Durable Object call; rate-limit refusals need the day's salt, which the Worker fetches from the
  Durable Object once per isolate.
- The Worker builds the forwarded request from an allowlist of headers: `Authorization`,
  `Idempotency-Key` and `Content-Type`, plus the `X-Visitor` it sets. Nothing else crosses, so no
  IP, `X-Forwarded-For`, location or `cf` data reaches the Durable Object or the engine. The
  Durable Object adds `X-Engine-Api`.
- Show actions need the buyer token (an HMAC the engine recomputes; nothing about it is stored).
- Abuse limits: Section 10's rate limits, 10 shows an hour and 30 minutes a day per visitor, one
  running show per visitor, 2 shows at once, the show-less wake cap, the daily budget.

### Inside the container

- `enableInternet: false`. The engine has no reason to call out.
- PostgreSQL listens on 127.0.0.1. Pretend Bank and its callback route are on a connector bound to
  `127.0.0.1:8090`, which nothing outside the container can reach. Port 8080 serves only the API,
  and 8081 only health and the engine report (D37). None of this depends on the source address of
  the platform's traffic, which is not documented; M9 records what the engine sees.
- The engine trusts `X-Visitor` and `X-Engine-Api` because only the Durable Object can reach the
  container's ports, and the Worker forwards allowlisted headers only.

### Secrets

- None in the repo. `.dev.vars`, `.env*` and `.tools/` are gitignored.
- The only secrets are the deploy credentials, `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID`,
  stored by the owner as repository secrets (no `production` environment since 2026-12-09, D28).
  The token has Account > Workers Scripts > Edit and Account > Containers > Edit, for this one
  account. `deploy.yml` passes them to `wrangler-action` and to the steps that run wrangler, and
  nowhere else; the registry password that the image cleanup asks wrangler for lasts 5 minutes and
  is masked in the log.
- The visitor-hash salt is made by the Durable Object and the buyer-token key by the engine at
  each start. Neither is configured, so there is no app secret.
- GitHub Actions are pinned to commit SHAs, and base images to digests. Maven versions come from
  the Spring Boot BOM; npm from `package-lock.json`. The Maven Wrapper refuses a Maven download
  whose SHA-256 differs from `distributionSha256Sum`, and every Maven run of the repository takes
  its downloads from Maven Central only (`.mvn/settings.xml`, passed by `.mvn/maven.config`,
  Section 13). Checked on this machine; CI first runs it in M7.

### Privacy

- No cookies, no local or session storage, no analytics, no third-party requests (fonts are
  self-hosted).
- IPs are used only in the Worker, as a daily-salted hash (IPv6 by its /64), for limits.
  Rate-limit keys use the same hash.
- Workers invocation logs are off (`observability.logs.invocation_logs: false`, D38): they would
  record request headers, the visitor's IP included, for 7 days. Console logs from the Worker, the
  Durable Object and the engine never contain IPs, buyer tokens, idempotency keys or visitor
  hashes. M5 checks the engine's log and M9 the Cloudflare logs.
- Checked in M5 (`TASKS.md`, "Verified in M5"): the engine writes no line per request (Tomcat's access
  log is off, `spring.mvc.log-request-details` false, and no code of the API logs a request); a
  show's lines are its own (ending, the bots' stop, its end with the result). `scripts/check-log.mjs`
  searches a log for the visitor hash, the buyer token, its mac, every idempotency key that
  `scripts/play.mjs` used, IP addresses and request lines; from the first API request on, the dev
  engine's log of two whole shows had none of them but the once-per-start line of the first request's
  address (Section 9), which on Cloudflare names the platform's address, never a visitor's. The dev
  engine's start-up has the embedded PostgreSQL's own listen addresses (loopback); the container's
  PostgreSQL logs apart from the engine (Section 9, M8a). `ApiContractTests` makes the same search of
  the test log during a whole show over HTTP.
- Nothing in the repo or on the page names the owner beyond the public portfolio origin in the CSP.

## 12. Testing

Run Java builds from PowerShell with the portable JDK (`scripts/env.ps1`). Run everything with
`./mvnw` or `npm`; nothing needs Docker on this machine.

| Layer | What | Where it runs |
|---|---|---|
| Unit (JUnit 6) | `ShowClock`, gate, estimate (a rate of 0 included), shuffle, seat suggestion, request hashing, problem details, the buyer-token HMAC, the local-port filter | Here and CI |
| Seeded randomized | Random sequences of hold, extend, release, expire, pay, callback, reconcile and away against a small model. The seed is printed; `-Dseatrush.seed=N` reruns one (D29) | Here and CI |
| Database integration | The same tests on real PostgreSQL 18: zonky embedded-postgres 2.2.2 with the binaries BOM pinned to 18.7.0, which runs PostgreSQL 18.7 (`-Dseatrush.test.db=zonky`, the default) | Here |
| | Testcontainers 2.0.5, `postgres:18`, started by the same extension (`-Dseatrush.test.db=testcontainers`) | CI |
| Concurrency | 5,000 virtual threads race for 100 seats with random holds, payments and expiries; SQL checks: no seat with two tickets, sold no more than capacity, captured payments equal tickets, every charge has a ticket or a refund; races and tries at taken seats counted | Here and CI |
| Payment orders | Every order of the four settle paths (6.4), a void racing a late charge in both orders, a retry after `202`; the assertion that no bank call runs inside a transaction | Here and CI |
| Two shows | Two shows with different clocks, one fast-forwarded: no sweeper or statement touches the other show's rows or change stream; every SQL statement that uses `:now` filters on `show_id` | Here and CI |
| Fault injection | Bank answers late, connection dropped, callbacks duplicated and reordered, reconciler stopped mid-step and rerun | Here and CI |
| Checker must fail | The end-of-show check run against a deliberately broken booking path must report seats with two tickets (6.5) | Here and CI |
| API contract | Every endpoint and every error code over HTTP on random ports; `/bank/*` and `/actuator/*` are `404` on the API port and `/api/*` on the other two; the load-test routes are `404` without their profile; one example `/state` response, checked by the engine's tests and parsed by the game's tests | Here and CI |
| Native | None for now. The `nativeTest` job planned for M7 (`./mvnw -PnativeTest test` with a `postgres:18` service, and a test database branch for an already-running database) was dropped by the owner on 2026-12-09, to keep the project simple; the native image is first built and run with the container image, the step after M7 | CI, with the image build |
| Worker | Vitest on pure modules: routing, origin check, header allowlist, IPv6 /64 keys, limits, the budget from stored intervals, idle-stop decisions from engine reports (an open engineer view included), the uptime cap and drain, show-less wakes, a throwing alarm handler (the next alarm is still set; a request re-arms a missing one), salt and hash, header template, the constant name and location hint; a fake container port | Here and CI |
| End to end, local | `wrangler dev` with the dev config, the engine on `localhost:8080` and `8081`, `node scripts/play.mjs http://localhost:8787` plays a full show and prints the result | Here |
| Game | Type checks, state-machine unit tests, and browser checks in the installed Edge or Chrome (Playwright): 390x844, 844x390, 1440x900, reduced motion, a cross-origin frame with the portfolio's sandbox attributes, keyboard-only play, the first screen with the engine stopped, focus moves that don't scroll the host page, `away` and `leave` sent with `keepalive`, no console errors or CSP violations | Here and CI |

The engine's database tests pick zonky or Testcontainers through one JUnit 6 extension, not
`embedded-database-spring-test`, which lists Spring Boot only up to 4.0. The extension
(`TestDatabaseExtension`, applied with `@WithTestDatabase`) starts one database per run
(`RunDatabase`) in JUnit's root store, which closes it at the end of the run. Changed in M1: the
Testcontainers branch uses the same hand-over instead of `@ServiceConnection`, because
`@ServiceConnection` ties a container to a Spring context, and the plan is one database per run
whichever branch runs.

Changed after M1's two reviews, in the test code only:

- Spring gets the database's URL from a context customizer (`TestDatabaseContextCustomizerFactory`,
  in `META-INF/spring.factories`), not from `spring.datasource.*` system properties. Only contexts
  of `@WithTestDatabase` classes see the database, and a `@SpringBootTest` class without the
  annotation is refused before its context is built. With system properties, such a class passed
  or failed depending on which classes ran before it.
- At the end of the run, the Spring contexts built on the database are closed, newest first,
  before it stops. Spring keeps test contexts cached until the JVM exits, so before the change
  PostgreSQL stopped under their open connection pools; from M2, sweepers, the reconciler and bots
  would have met a stopped database at the end of every run.
- Those contexts also leave Spring's test context cache (second review). The cache lives as long
  as the JVM, so a second run in the same JVM (Surefire rerunning failed tests, a JUnit suite)
  started a new database but got the first run's closed contexts back, and failed. Reruns stay
  off all the same: a rerun hides a failure.
- zonky keeps its binaries and data in `.tools/embedded-pg` (gitignored), never in the system temp
  folder and no longer in `engine/target`: after a forced stop of the dev engine, `mvn clean`
  deleted the running server's lock and pid files but not its folder, and the server could then
  be neither found nor stopped. Each start first stops any PostgreSQL that a killed JVM left there.
  That clean-up is best effort: whatever fails in it is logged, and the start goes on.

### The seat tests as built (M2)

Results and dates are in `TASKS.md`. All run on the run's PostgreSQL 18; the clock is one moved by
hand (`ManualWallClock`) except where it says otherwise.

- Concurrency (`SeatConcurrencyTests`, seeds 1 to 5): 5,000 buyers on virtual threads, 100 seats
  (10 rows of 10), all let loose at once, the show's real sweeper running. Holds last 200 ms of show
  time on the system clock (the sweeper every 50 ms), so holds run out while their buyers think.
  Each buyer's plan comes from the seed: up to 3 attempts at popular seats (some with the fallback),
  a pause of up to a hold length between attempts, then pay at once, think up to two hold lengths
  and pay, extend then pay, release, or walk away. Besides the three seat counts it checks that
  every sale the engine reported is a ticket and nothing else is, and that replaying the show's
  stream gives every seat's final state. Its `races` comes from 5,000 buyers starting at once on a
  pool of 10 connections, so it is no forecast of a real show's: a version that spread the
  arrivals over a second counted far fewer (TASKS.md has both).
- Model (`SeatModelTests`): 1,000 sequences of 30 random steps (holds, some with the fallback,
  extensions, releases, time passing, sweeps, sales, suggested-seat reads) on one row of 5 seats,
  3 buyers and 2 extensions, each sequence its own show, 8 at a time. After every step the answer,
  every seat row, the new stream changes and the counters must match the model, and the tickets
  after every sale. The master seed is random and printed; a failure names its sequence's seed and
  lists its steps, whether the engine disagreed with the model or a step threw. (Changed after
  M2's review: a step that threw named no seed, and the master seed cannot be given back, so such a
  failure could not be rerun.)
- Two shows (`TwoShowsTests`): seats with the same numbers held in both shows, one show
  fast-forwarded, both real sweepers on one clock moved by hand. It also runs the sweep statement
  without its show filter in a transaction it rolls back, to show the setup would catch that.
- Checker must fail (`CheckerMustFailTests`): see 6.5. Two buyers on one seat, then the
  concurrency test's crowd of seed 1, on the broken path and its schema copy.
- The statement check (`ShowFilterCheckTests`): see 6.3; planted statements, a planted Java file
  among them, must fail it. It checks for violations before it looks for the six known
  statements, so a statement that loses its filter fails as a violation.
- From M2's review (`TASKS.md`, "Review of M2"): the reviewer's `ReviewHoldSweepDeadlockTests` (a
  hold that meets the sweep freeing its buyer's own seat), `ReviewSeatSweeperTests` (a sweep that
  fails with an `Error`) and `ReviewShowFilterCheckTests` (a `UNION` branch without the filter),
  kept as written; and tests of the fixes in `SeatServiceTests` (the sweep skips a locked seat),
  `SeatSweeperTests` (an `Error` is counted and the next sweep runs), `ShowFilterCheckTests`
  (set operations and `;`) and `SeatModelTests` (a sequence whose engine throws names its seed).

### The payment tests as built (M3)

Results and dates are in `TASKS.md`. They run in one Spring context (`@PaymentTest`): the engine
with its web server on random ports, the bank's connector included, and the shipped timings, so
the staged timeout is a real 4 s read timeout against a real 6 s late answer. Two things differ from
the engine: a wall clock moved by hand (`MutableClock`, for `next_check_at`, claims and the bank's
callback times) and the bank client with faults (`FaultyBank`: a charge dropped before the bank, a
charge held on its way, a refund whose answer is lost, an action just before a void or just after
a status query, the reconciler stopped at a chosen bank call). Each show has its own show clock,
moved by hand.

- `PaymentOrderTests`: an answer in time; the staged timeout and the retry; each order of 6.4, the
  slower path naming the same ticket; the retry and the reconciler at the same moment, made to meet
  in three orders (the reconciler holding the charge it found while the retry runs; the retry's
  charge held while the reconciler runs; both let go at one barrier). Left to timing, the
  reconciler's lease once ran after the retries had finished and met none of the payments
  (TASKS.md).
- `VoidRaceTests` (both orders of a void and a late charge, and a payment the bank never saw),
  `CallbackTests` (duplicate copies, in turn and at once; a refund's event first; a capture after
  the hold was lost), `IdempotencyTests`, `ReleaseWhilePayingTests` (with the race of 6.3),
  `BankCallsOutsideTransactionsTests`, `PortTests`, `PretendBankTests`, `MoneyCheckTests` (each
  count made non-zero), `BackgroundJobsTests` (the two jobs started by hand, running on their own).
- `PaymentFaultInjectionTests`: 1,000 payments, each for a hold in a show of its own, 100 at a time.
  The faults and the follow-ups are listed in the class; the seed fixes each payment's plan, not
  which thread wins a race. The wall clock runs at three times real time while the payments are
  made, then moves 5 s a round until every payment is settled and every callback copy sent; at the
  end it checks the money and seat counts and that every `201` named the ticket in the database.
  (Its clock first moved a fixed step per loop, so its speed against real time followed the
  machine's load; in one run every late answer was settled by a callback before the timeout, and
  no staged `202` happened.)
- The test contexts share the run's one database, and Spring keeps contexts open between test
  classes, so one context's background jobs would lease and settle another's payments at moments
  no test controls. `TestDatabaseContextCustomizerFactory` therefore sets
  `seatrush.jobs.auto-startup=false` in every test context; tests run the jobs by hand
  (`reconcileOnce()`, `deliverDue()`) or start them. For the same reason the reconciler serves only
  the shows of its own engine (6.4), and the RANDOM_PORT contexts put the bank's connector on any
  free port.
- Broken copies (TASKS.md, "Verified in M3"): a timeout path that leaves the key in progress, a
  `settle()` without its "already settled" check, a void that overwrites a charge, and a release
  that looks for payments inside its own update each failed the tests meant to catch them. The
  fault-injection run alone did not catch the void that overwrites a charge: its interleavings never
  met that window, which the dedicated test makes.
- From M3's review (TASKS.md, "Review of M3"): the reviewer's `ReviewStagedFlagTests` (a staged
  first call dropped before the bank must say `staged: false`), kept as written; and tests of the
  fixes in `ReleaseWhilePayingTests` (a release during the real pay request, paused while it
  records its payment), `IdempotencyTests` (a second key that captures while the first key's staged
  call waits gets the same answer as the first) and `BackgroundLoopTests` (a start while a stop
  waits for a run leaves only the new thread running).
- From M3's second review (TASKS.md, "Second review of M3"): the reviewer's
  `ReviewSecondKeyRaceTests` (a second key paused between its look for the hold's payment and its
  lock, while the first key buys the hold, must answer for that payment, not `hold_expired`), kept
  as written; and tests of the fixes: `MoneyCheckTests` (a buyer charged once without a ticket is
  not charged twice; a buyer without a ticket charged twice is; a ticket whose charge the bank holds
  against another payer lacks its charge), `PaymentOrderTests` (a retry after a first call that
  never reached the bank answers `retryFoundCharge: false`, and a second key the same; the staged
  retry `true`), `VoidRaceTests` (a retry, or a second key, after the hold was lost makes no charge
  when no earlier try did: the key voided, the payment cancelled, `hold_expired` without a refund),
  and `PortTests` (`[::1]` must reach the API port before its refusal on the bank's port counts).
  `BuyerRowLockTests` shows, for M4, what a hold waits for on its buyer's row (6.3).
- Found by M3's review: no test ran real payments for many buyers in one show, though the table
  above lists them (the seat tests sold through stand-in payment rows, and the fault-injection run
  gives each payment a show of its own). Built in M4, below.
- From M3's third review, committed in M5's review (`TASKS.md`, "Third review of M3"), each shown to
  fail on a copy of the code with what it guards taken out: `ReviewSettleLockTests` (a second
  settle of a payment waits for the first's lock on the payment, not at the seat),
  `ReviewLayerTwoRefundTests` (a ticket refused by layer 2 for the buyer is refunded, `409
  payment_refunded`, on the answer path and on the callback path with a retry after it),
  `ReviewReconcilerRetryTests` (a reconciler bank call that gets no usable answer is tried three
  times in all, the second try answering after one failure; the plain client does not retry) and
  `ReviewTwoKeysInsertRaceTests` (a second key whose insert meets `payments_one_live_per_hold` takes
  the first key's payment).
- From M5's review: `PayAfterEndTests` (a pay request once the show is over: a payment the bank never
  saw is voided and cancelled, `410 show_ended`; "Try again" after a lost answer settles the first
  call's charge, `retryFoundCharge: true`; a new key makes no payment).

### The show tests as built (M4)

Results and dates are in `TASKS.md` ("Verified in M4"). The tests' JVM runs virtual threads on 2
carrier threads, as the engine does (Surefire's `argLine`; `ShippedSettingsTests` checks it).

- `ShowQueueTests` (no database): the shuffle over 10,000 shows from the fixed master seed 20261204,
  each with the engine's own shuffle stream, the visitor's place tested with chi-squared (360
  degrees of freedom; `ChiSquared` is checked against values worked out by hand); admission order is
  queue order, at most 12 a second of show time; the gate's other rules; one place per buyer; the
  same queue run at normal speed and fast-forwarded admits the same buyers in the same order at the
  same show times. `WaitEstimatorTests`: the gate's rate before 2 s, the measured rate over the
  window, the window's end, a rate of 0.
- `LiveShowTests` and `InProcessShowTests` run in their own context (`@ShowTest`: the engine on
  random ports, the real wall clock and bank client), on real time. The first makes the gate stop
  (one seat, held by the visitor) and checks that bots arriving then are marked `none` in the wait
  log; the second is the seeded full show with the visitor driven by the test (skip, the suggested
  seat, the staged timeout, the retry), with the reconciler and the callback sender running as in
  the engine, and prints its result, its wall time and the heap's peak. The sender serves every
  event in the one test database, so while it runs it also sends other contexts' leftover events,
  which the show's engine answers `404` and the bank counts as sent; no test depends on those
  leftovers.
- `ShowCheckTests` plants buyer rows to make each part of `outOfOrderAdmissions` and the estimate
  errors non-zero; `SeatCountsTests` checks the gate's counts (a run-out hold counts as free) and
  the end's release of open holds; `ShowSettingsTests` the settings file, strictly read.
- `SeatConcurrencyTests` now runs in the payment test context and its buyers pay through
  `PaymentService` (`Crowd.paying`): 5 in 100 staged, 5 with the answer lost after the bank charged
  (`FaultyBank.loseNextChargeAnswerOf`, new), 3 dropped before the bank; after a `202`, retries with
  the same key or none; after a final answer, 1 in 10 sends the key again and must get the same
  answer. Once the crowd is done, the callbacks and the reconciler settle the rest, and each seed
  checks captured payments against tickets and the three money counts. The payment plans come from
  a stream of their own, so each seed's seat plans, and the broken path's crowd of seed 1, are as
  before.
- `SeatModelTests` runs in the payment test context too. Its 1,000 seat-only sequences are as
  before; a second run of 300 sequences, one at a time, adds pay steps (with the answer lost or the
  call dropped), retries with a key used before, callbacks (one copy of one of the bank's events,
  delivered to `onBankEvent` as the sender would and counted at the bank) and reconciler runs after
  the wall clock moves on 0, 21, 31 or 61 s. `PaymentModel` predicts every answer, every payment's
  row (status, flags, path, reason, `next_check_at` while open, settlement time), the bank's rows
  and its events; after the 30 steps the jobs settle what is left and the money and seat checks must
  be clean. Each sequence runs alone because the wall clock and the reconciler serve every show.
  Since M6's fourth review a reconciler step's new seat changes are compared in seat order: one run
  settles its payments in the order the lease's `UPDATE ... RETURNING` gives them, which nothing
  fixes (6.4), and `PaymentModel` settles them by `next_check_at`, so the test failed, with the
  engine right, whenever one run sold two seats in the other order (1 of 23 runs, as the review
  counted them). The sales of one run are of different seats for different buyers (a hold has one
  live payment, a buyer one held seat, and a sale needs the seat's current hold), so none changes
  another's outcome, and they share the step's show time; the stream gives each seat's changes in
  commit order (6.3), and a reader ends with the same seats either way. A fixed-seed test keeps the
  sequence the review found.
- From M4's review (`TASKS.md`, "Review of M4"): the reviewer's `ReviewCapturedBeforeHoldEndTests`
  (a payment the reconciler captures in the second before the hold's time is up must make the
  visitor done with a ticket) and `ReviewConductorPollingTests` (while the gate waits for seats, at
  most two reads of the counts per 50 ms of show time), kept as written; the reviewer's
  `ReviewVisitorBeforeAdmissionWriteTests` (the visitor's hold must not commit before their
  admission's write), changed so that its hold runs on a thread of its own: as written, the test
  kept the lock the write needs until the hold returned, so a hold that waits for the write would
  have waited for the test. Tests of the fixes: `VisitorHoldTests` (a capture after the hold's time
  is up but before the sweep gives the ticket; the sweep freeing the seat first sends the visitor
  back to choosing, and the payment is refunded; a hold without a payment sends them back at once),
  `ShowSpeedTests` (a fast-forward that ends at a sell-out with the visitor in the queue, or with
  the show at its ceiling, is written then, not at the show's end), `ShowEndReleaseTests` (a seat
  whose payment is cancelled while the end waits for payments is released), `ShowCheckTests` and
  `LiveShowTests` (`noEstimate` counts buyers never admitted), and `ShippedSettingsTests` (the
  engine's parallelism in JVMs of their own, started without Surefire's and with 4 processors: 2,
  or the 3 a JVM was started with).
- From M4's second review (`TASKS.md`, "Second review of M4"), the reviewer's four tests, kept as
  written: `ReviewHoldAfterCaptureTests` (a visitor whose payment the reconciler captured gets no
  second seat, and the bank no second charge), `ReviewTurnAfterSellOutTests` (a visitor whose pay
  request answers `hold_expired` after the sell-out is done, `sold_out`, and the show ends),
  `ReviewGateFreeSeatsTests` (a hold that commits between the gate's read of the seats and its
  comparison lets nobody in) and `ReviewGateRateTests` (no database: after a wait, at most 12
  admissions in any second). Tests of the fixes: in `SeatServiceTests`, a buyer who has a ticket
  holds no seat, free or taken, with the fallback or not, and a sale held open while the hold waits
  for it in `seats_one_hold_per_buyer` leaves the buyer no second seat; `aBuyerGetsOneTicket` now
  plants its second hold past the seat service, and so does the third M3 review's untracked
  `ReviewLayerTwoRefundTests`; `GateChoosingTests` (a release held up just after its commit: the
  gate lets nobody in for the seat it freed); `BotsStopTests` (a bot whose hold runs across the 3:00
  stop and fails is done, `stopped`, at once; a sale after the 3:00 stop of the last seat ends a
  queued visitor's wait, `sold_out`, and the show). Each of the show tests holds one request up with
  a stand-in for a service (a subclass whose method waits for the test) on a wall clock moved by
  hand.
- From M4's third review (`TASKS.md`, "Third review of M4"), which found turns, the bots' plans and
  the gate's rate from below untested: `TurnTests` (one seat and one bot that never buys, on a wall
  clock moved by hand: a turn that runs out makes the visitor done, `turn_lost`, and lets the next
  buyer in; each extension adds a turn's length, up to the extensions allowed, then
  `no_extensions_left`; a turn extension while holding and a payment from the queue are
  `not_your_turn`, the payment answered at once on a thread of its own, so that a payment let
  through to wait for an admission fails the test instead of hanging it); `BotPlanTests` (no
  database: the same seed gives the same plans, every draw within its range and spread across it,
  and each plan from its own stream); and in `ShowQueueTests`, the gate's admissions at exactly 12
  a second, from the doors and after a wait for seats (a gate that moved each next token on from its
  admission, 84 ms apart, passed every other test). `ApiContractTests` covers the rest over HTTP:
  a hold and a turn extension before the doors open (`not_your_turn`), a skip during the turn
  (`not_in_queue`) and the shipped cap of 10 turn extensions.
- From M5's review: `ExtendWhileAwayTests` (the visitor's hold extension, held up after its
  statement while the page goes away: the hold's end in memory is the pushed end the database has,
  the visitor still holds the seat past the extension's end within the pause, and the first poll
  gives the hold what it had left at the away), the same way.
- From M5's second review: the review's `ReviewAwayPushAtHoldEndTests`, kept as written (the away's
  push held up after its statement with 1 ms of the hold left, while show time passes the old end
  and the conductor looks; and a control without the look), and `HoldShiftRaceTests`: a hold made
  while away, its push held up the same way while show time passes the hold's own end; and a pay
  request answered `hold_expired` while the away's push, or the visitor's extension, read show time
  1 ms before the hold's end and waits for the seat's row, which a transaction of the test's keeps
  locked (`FOR UPDATE`). In each, the visitor still holds the seat the database holds for them, with
  the database's end in memory.
- From M5's third review: the review's `ReviewPayAnswerAfterShiftTests`, kept as written: the pay
  request and a shift in the other order. The away's push, or the visitor's extension, lands in the
  database and in memory, and its busy mark ends, before the show reads the pay request's
  `hold_expired` (a stand-in payment service holds the answer back). Only the second half of the
  pay request's condition, the hold's end in memory has passed, then keeps the visitor holding the
  seat: a copy of the engine without it fails both tests, and the review found that copy passing
  every other test (`TASKS.md`, "Third review of M5").

### The API tests as built (M5)

Results and dates are in `TASKS.md` ("Verified in M5"). They run in a context of their own
(`@ApiTest`): the engine on random ports, the shipped payment timings (the staged first payment
times out after 4 s of real time), and the API's shows small (one row of 4 seats, no bots) on a wall
clock moved by hand (`ApiTestConfiguration`), with the shipped limits: 2 shows, 60 s of quiet, 3
minutes of pause.

- `ApiContractTests`: a whole show over HTTP (create and its replay with the token made again, the
  doors, the turn and its suggested seat, a hold and its extension, the staged `202`, a release
  refused while the payment is open, the retry's `201` and its replay, the payment's status, the ticket
  in the state, `leave`, an action after the end, the result), with a search of the test log during
  it; and every engine code of Section 5's table, each with its status, `type` and
  `application/problem+json` (`ApiClient.assertCode`; until M5's second review,
  `payment_in_progress`, `show_ended` and `server_full` were checked for their status and code
  only). Other buyers' holds are planted in the seat rows; `internal_error` comes from a route of
  the test context that throws (`ApiTestConfiguration.FailingRoute`). Also the crowd routes' `404`
  without their profile, and the shape of `shared/state.example.json` against a real answer.
- `ShowLimitsTests`: a third show (`server_full`), a second show of one visitor (`replaced`), quiet
  after 60 s without a poll (not at 59.9 s; the end is awaited on the show's result, not by polling,
  since a poll handled before the show's next look would start the 60 s again: M5's review), away for
  2 minutes without a poll with the hold's remaining time unchanged, and the engine report as shows
  start and end.
- `ShowEndKeysTests` (after M5's review): once the show has ended, an action's key replays its
  answer, the same key with another request is `422`, and a new key is `410 show_ended`, which it
  keeps; "Try again" while the show's end waits for the open payment settles the charge of the
  staged first call (`201`, `settledBy: "retry"`, `retryFoundCharge: true`, the result's checks 0),
  and a new key for the hold makes no payment. The review's `ReviewReplayAfterEndTests`, kept as
  written: a payment's stored `201` replayed after the show's end, and "Try again" after the
  callback and the end returns the ticket.
- `CrowdRoutesTests` (profile `loadtest`): a crowd show, its buyers joining before and after the
  doors, their polls (5 s waiting, 1 s admitted), a hold and a payment, and its end.
- `ManagementPortTests` and `PortTests` (extended): `/actuator/*` answers `404` on the API port and
  `/api/*` on 8081 and 8090; 8081 serves health and the engine report and nothing else, `/error`
  included.
- `PackagedJarIT` (after M5's review; Failsafe, which `verify` runs after `package`): the jar's
  `Start-Class` is `EngineApplication`, the jar holds no class from `src/test`, and `java -jar`
  starts it on free ports against the test database, its health `UP`.
- `scripts/tests/check-log.test.mjs` (after M5's review; `node --test "scripts/tests/*.test.mjs"`,
  no Maven): the log checker finds IPv6 addresses in every form (compressed, link-local with a zone,
  in brackets with a port, IPv4-mapped, the full form), IPv4 addresses, the secrets and lines per
  request, and nothing in times, a show's id, `Foo::bar`, a MAC address, a Java version or Spring's
  banner.

### The Worker tests as built (M6)

`npm test` runs Vitest 5.1 in Node on the Worker's real modules and the real `EngineHost` class.
`cloudflare:workers` is aliased to a small base class (`worker/test/support/cloudflare-workers.ts`);
the object's SQLite is Node's own (`node:sqlite`), so the statements of `host-store.ts` run as
written; the container, the engine behind its two ports, the namespace, the alarm and the rate
limiters are fakes (`worker/test/support/fakes.ts`). Time is Vitest's fake `Date`, and a harness
runs each alarm when it falls due, so hours of awake time take milliseconds. The files:
`engine-stub` (D2 and D35, with a scan that no other file names an object), `headers` (the
`_headers` generator), `visitor` (the /64 key and the hash), `host-rules` (the budget, the rollover,
each stop decision and the next alarm, as pure functions), `worker` (refusals with no Durable Object
call, the allowlist, the salt cache, the rate limits, the API headers), `engine-host` (each rule
through the alarm, the engineer view, the alarm's own guarantees, the drains, the visitor limits,
the wake cap, the stats copy, the HTTP transport across an eviction and after a stopped session,
and the Worker and the object together), `engine-ports` (which transport, and the ports each
reaches) and `cpu` (the measurement behind `limits.cpu_ms`, Section 13). They do not run workerd:
`wrangler dev` against the dev engine covers that (`TASKS.md`, "Verified in M6"), and M9 the
platform. Added in M6's review: `ReviewShowCreationRace` (the reviewer's four tests) and, in
`engine-host`, tests that hold one request to a container port (`holdPort` in the fakes: the engine
answers at once and the answer waits, or the request waits before the engine sees it) while the
alarm or a Join runs, so the interleavings the input gate allows run in order: a Join on its way
while the alarm decides an idle stop or a drain's, a report answered before a show was made, a
readiness answer after the wake's 90 s, a `201` after the container's exit; and the drain's grace
and the exact end of a show. Added in M6's second review: `ReviewAlarmAfterAwait` (the reviewer's six
tests: the alarm's decisions after its probe or its report, and `POST /wake`'s answer) and, in
`engine-host`, a test for each other await after which the object acts: an early wake answered after
the container exited, a drain from a forwarded request's answer or from `inspect()` after the exit,
`/engine/stats` read after it, a Join whose wait for readiness crossed 2 h 50 min or the visitor's
10th show of the hour, and a visitor's Joins on their way counted against the hour until their shows
are counted. Added in M6's third review: `ReviewStatsReportFailures` (the reviewer's four tests: a
13 s report outage with the engineer view open, and the same with it closed; five stats requests
while a refresh is on its way; a lost `201`, its retry and a reload) and, in `engine-host`, tests of
the alarm's three failed reports with the view open, one refresh at a time and the pause after a
failed one, Joins whose answer was lost (counted against the hour and the day until a report asked
after the loss, a `201` for their key, or their container's exit), and a test for each guard that
had none, each failing with its guard alone undone: a Join's check of its wake after the wait, the
key de-duplication of Joins on their way, the probe's check that its wake is still the open one, and
`/engine/stats` and `/status` while the engine is being stopped. Added in M6's fourth review:
`ReviewIdleAlarmReportFailures` (the reviewer's three tests: a report outage at the alarm that the
copy's projected idle stop brought, after a wake with no show and 5 minutes after the last show,
each with a show made since that report, and a control at a regular minute alarm); in `host-rules`,
the stop order (a stop that needs no report is recorded under its own rule though 3 reports failed)
and the plan after a failed report (a minute later; only a stop that needs no report comes sooner);
and in `engine-host`, a report outage across the 45-minute drain's start (three reads a minute
apart), the three behaviours of the stats refresh that had no test (a good report read by the
refresh starts the count again; the pause after a failed refresh holds for its wake only; a refresh
that throws counts as failed), the refusals' `Retry-After` after a lost Join that made no show and
one that did (the hour's and the day's), and the second review's accepted corner, a Join on its way
counted twice (at 9 counted shows, and at 10, where the refusal may end when the oldest leaves).
Added in M6's fifth review: `ReviewPlannedStopAndDayRefusal` (the reviewer's two tests: an alarm
planned for the 10-minute rule, which a Join puts off, and a visitor told 00:00 UTC for a show the
engine had just ended); in `host-rules`, the next read a minute after the failed one; and in
`engine-host`, an alarm planned for the 3 h stop that 00:00 UTC cancels, a stop that needs no report
still made on time without a read, the day's refusal for a show the last report saw running (a
minute before that report, 00:00 UTC after it), a show known to run until its report was asked for
(not answered) and never earlier than already known, and the two branches of the fourth review's
`Retry-After` rule that no test held (the hour's sooner end when a counted show leaves it, and the
day's minute capped at 00:00 UTC). Added in M6's sixth review: `ReviewKnownTimeFromArrival` (the
reviewer's four tests: a show whose end came in a slow answer, and a lost Join's show first learned
from the ended list and re-opened by a stale report, each told 00:00 UTC and then let through, and
the known time of each never taken back) and, in `engine-host`, an ended show known to run until the
asking less the time since its end, then pinned by a later report (a minute, then 00:00 UTC); a show
its container's exit ended counting in full, before and after another container's first report; an
ended show's end made final by the exit (a minute before it, 00:00 UTC after); the end a stop gave a
show kept against the next wake's report in development; and, on the store, a show's final end and
known time kept against a report answered before them and read after them (an ended listing; a
running one that re-opens the show), and an ended show's end made final by the first report asked
after it that no longer lists the show, not by one asked before.

### Load test (D33, D34)

Dropped by the owner on 2026-12-09 with M13, in the re-plan after M7: the page and the README
publish no load-test number. The design below is kept in case it is ever run; the crowd routes it
uses exist since M5.

- `loadtest/`: Java 25, `java.net.http.HttpClient`, one virtual thread per buyer. It uses a crowd
  show (Section 5, `loadtest` profile only): N seats, no bots, and HTTP buyers that join through
  `POST /test/crowds/{showId}/buyers`. In the queue they poll every 5 s (`nextPollMs`), then every
  second once admitted; they hold, pay (1 in 10 first payments staged to time out) and finish. The
  contract for these routes is fixed in M5, with the rest of API v1.
- `load-test.yml` (run by hand) builds the engine image with `scripts/build-image.sh` (same
  Dockerfile, context and commit as a deploy) on a GitHub `ubuntu-latest` runner and runs it under
  `docker run --cpus=0.25 --memory=1g`, the live size. The generator runs on the same runner,
  outside that limit. Native builds are not bit-for-bit reproducible, so the result records its own
  image digest and base image digests, and the page calls it "built from the same code", not "the
  deployed image".
- First size: set from M8b's capacity numbers; the plan is 2,000 buyers for 432 seats. Later runs
  grow it while the 95th-percentile hold time stays under 100 ms and every invariant holds. The
  page publishes what was run, never an extrapolation.
- Booking latency (hold and pay, request to answer) is reported apart from polling (latency and
  rate), so the number describes booking, not polling.
- Tomcat's `max-connections` and `accept-count` are raised for the test, and the values are
  published with the result.
- Output, `results/load-tests/<date>-<commit>.json`: date, commit, run URL; runner (`nproc`,
  `lscpu`, `free`); the engine's CPU and memory limit; JDK, Spring Boot and PostgreSQL versions;
  image digest and base image digests; settings; buyers, seats, duration; p50, p95 and p99 for hold
  and pay, and for polls apart; errors by code; invariants (`secondTicketsRefused`,
  `seatLedgerMismatches`, `chargedTwice`, `chargesWithoutTicketOrRefund`,
  `ticketsWithoutOneCharge`, `outOfOrderAdmissions`).
- The workflow regenerates `results/load-tests/latest.json` and the README table by script and
  commits them with the result, as github-actions[bot], with the run URL in the message.
- The engineer view shows `latest.json` from the build, or "Not run yet."

### Start-up and capacity measurement (M8b, dropped)

Dropped by the owner on 2026-12-09, in the re-plan after M7, to keep the project simple: the start-up
and memory come from what M9 records on Cloudflare (the Durable Object's measured wakes, the
engine report's cgroup figures and the dashboard's metrics), and the cap of 2 shows at once stays
as set. The plan was to run each image 5 times under `docker run --cpus=0.25 --memory=1g` in CI,
time start to the first ready answer, record peak memory, find how many shows fit with the
95th-percentile hold time under 100 ms, and commit `results/startup/<date>-<commit>.json`.

## 13. Repository, deployment and the owner's one-time actions

### Layout

```
engine/            Spring Boot app: pom.xml, src/, Dockerfile, entrypoint.sh
loadtest/          Java load generator
worker/            Worker and Durable Object (TypeScript), Vitest tests
game/              Vite + TypeScript + Preact game; public/_headers is generated
shared/            show-settings.json, the example /state response (state.example.json, M5),
                   repo.ts (REPO_URL, the repository the engineer view's code links use, M7)
results/           startup/, load-tests/ and replays/ JSON, written by CI only
scripts/           setup-jdk.ps1, env.ps1, build-image.sh, play.mjs, check-log.mjs (M5), check-live.mjs,
                   ci-report.mjs (M7), results table generator
.github/workflows/ ci.yml, image.yml, deploy.yml, load-test.yml
pom.xml            Maven aggregator (engine, loadtest), with mvnw, mvnw.cmd and .mvn/
.dockerignore      keeps .git, .private, .tools, node_modules and target out of image builds
wrangler.jsonc     the static game (assets only, Step 4); wrangler.live.jsonc the shelved live
                   config; wrangler.dev.jsonc for local work
```

Since M4 the engine's build copies `shared/show-settings.json` into its jar as the classpath
resource `shared/show-settings.json` (an execution of `maven-resources-plugin` in
`engine/pom.xml`), so an image built with the repository root as its context carries the same file
as the page, and the engine registers it for a native image. The engine reads it strictly: a field
it does not read, a missing one or a value out of range stops it at start-up, so the page (M10)
cannot show a number the engine does not use. The constants of the earlier milestones
(`Hall.STANDARD`, `SeatSettings.STANDARD`, `PaymentSettings.STANDARD`,
`PretendBankSettings.STANDARD`) now come from it.

### This machine (Windows, no Docker)

- `scripts/setup-jdk.ps1` downloads Temurin 25 from
  `https://api.adoptium.net/v3/binary/latest/25/ga/windows/x64/jdk/hotspot/normal/eclipse`, checks
  it with `Get-FileHash` against the published `.sha256.txt`, and extracts it into `.tools/jdk-25`.
  `scripts/env.ps1` sets `JAVA_HOME`, `PATH` and `MAVEN_USER_HOME=.tools/m2` for the session, and
  `MAVEN_ARGS` with a local repository in `.tools/m2/repository`, because Maven's default local
  repository is outside the project. The Maven settings (`.mvn/settings.xml`: every repository
  mirrored to Maven Central) come from `.mvn/maven.config`, which Maven reads on every run of the
  repository, with or without `env.ps1` (checked here; CI and image builds first use it in M7 and
  M8a). Added in M1: Flyway's parent POM declares four repositories besides Central (Gradle's, an
  S3 bucket, GitHub Packages and a vendor feed), and Maven asked each of them for a file until the
  settings mirrored everything to Maven Central. (M1 first said two repositories, and first passed
  the settings through `env.ps1` only, so runs without it skipped the mirror; its two reviews
  corrected both.) A new Windows PowerShell window here has the Restricted execution policy, so
  run `Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass` in it before dot-sourcing.
- Engine: `.\mvnw.cmd spring-boot:test-run` starts a dev app (in `src/test`) with zonky PostgreSQL
  18, the API on `localhost:8080`, management on `localhost:8081` and Pretend Bank on
  `127.0.0.1:8090`. `scripts/play.mjs` sends `X-Visitor` and `X-Engine-Api` itself when it talks
  to the engine directly. If another program holds a port, add
  `"-Dspring-boot.run.arguments=--server.port=18080"` (M1 had to: another program here listens on
  `127.0.0.1:8080`). Stop it with Ctrl+C: Boot's shutdown hook closes the engine, then runs Boot's
  shutdown handlers, one of which stops PostgreSQL (a unit test checks that handler against the
  way Boot runs them; Ctrl+C itself was tried by hand in M1's reviews). A forced stop, or closing
  its console window, kills the JVM before that hook runs; the next test run or dev start stops
  that PostgreSQL, `clean verify` included, since it lives in `.tools/embedded-pg` and not in
  `target/`. By hand: `pg_ctl -D <data-dir> -m fast stop` from `.tools/embedded-pg/PG-*/bin`.
  Since M5 `engine/pom.xml` names the dev app, because M4's review added a second test class with a
  `main` (`ParallelismProbe`), and from then until M5 `test-run` stopped with "Unable to find a single
  main class". It names it for the goals run from the command line only (Maven's `default-cli`
  execution of `spring-boot-maven-plugin`), and names the engine as `start-class` for the rest: the
  jar's `Start-Class` and the native profile's `process-aot`. (M5 first set
  `spring-boot.run.main-class`, which it read as used by the run, start and test-run goals only. Its
  review found that Spring Boot's parent POM passes that property to every goal of the plugin, so
  the jar named a class that is only in `src/test` and did not start, and `process-aot` stopped on
  it too. `PackagedJarIT`, run by `verify` after `package`, now starts the jar, Section 12.) Then
  `node scripts/play.mjs http://localhost:8080` (or
  the port given) plays a whole show against it; `--report http://localhost:8081` prints the engine
  report around it, `--secrets <file>` keeps the values it sent for `scripts/check-log.mjs`.
- Worker: `npm run dev:worker`, which writes `worker/dev-assets/_headers` (the dev
  `frame-ancestors`) and runs `wrangler dev -c wrangler.dev.jsonc` on port 8787; run wrangler with
  `WRANGLER_SEND_METRICS=false`. That config has no `containers` block; its Durable Object uses an
  HTTP transport to `ENGINE_URL` and `ENGINE_MGMT_URL` instead of `ctx.container` (one interface,
  two transports: `worker/src/engine-ports.ts`). The config's `vars` set them to
  `http://localhost:8080` and `http://localhost:8081`; another port goes in a gitignored `.dev.vars`
  or on the command line, as M6 ran it here: `npx wrangler dev -c wrangler.dev.jsonc --var
  ENGINE_URL:http://localhost:18080`. Its static assets are a stand-in page (`worker/dev-assets`)
  until the game exists (M10). As built in M6:
  - `wrangler dev --help` (wrangler 4.171.0) shows no switch for containers. Its code has a hidden
    `--enable-containers` flag and a `dev.enable_containers` key (default true; a container needs
    Docker); a config with no `containers` block needs neither.
  - The HTTP transport never starts or stops the engine: "start" and "stop" change only what the
    Durable Object believes, so a show left running survives a "stop". It keeps that belief in the
    object's SQLite (`dev_engine_running`). M6 first kept it in memory, and in its first run here
    the alarm 38 s after the last request met a new instance of the object (workerd had evicted the
    idle one), which believed nothing ran and closed the wake as "found stopped" after 120 s
    (`TASKS.md`, "Found in M6"); Section 9 expects `ctx.container.running` to outlive an eviction.
    The belief holds only while the open wake was seen within the inactivity timeout (5 min; each
    alarm, every 60 s while awake, writes it): a `wrangler dev` stopped with the engine believed
    awake would otherwise leave an open wake that a later session counts as awake time, up to the
    dev budget. Such a wake ends as "found stopped" at its last sight plus 5 min, as in production.
- Game: `npm run dev` (Vite) proxies `/api` to `wrangler dev` on port 8787.
- Nothing here builds or pushes an image.

### Production config (as built in M6)

From the containers research (Cloudflare's get-started template of 19 Nov 2026), with the keys
checked against wrangler's configuration reference on 3 Dec 2026, then, in M6, against the schema of
wrangler 4.171.0 (`node_modules/wrangler/config-schema.json`). `wrangler.live.jsonc` (shelved since
D39; `wrangler.jsonc` until Step 4), comments left out:

```jsonc
{
  "name": "seat-rush",
  "main": "worker/src/index.ts",
  "compatibility_date": "2026-12-01",
  "assets": { "directory": "game/dist", "binding": "ASSETS", "run_worker_first": ["/api/*"] },
  "durable_objects": { "bindings": [{ "name": "ENGINE", "class_name": "EngineHost" }] },
  "exports": { "EngineHost": { "type": "durable-object", "storage": "sqlite" } },
  "containers": [{ "class_name": "EngineHost", "scheduling_policy": "durable_object",
                   "images": { "engine": { "dockerfile": "./engine/Dockerfile",
                                           "build_context": "." } } }],
  "ratelimits": [
    { "name": "API_PER_VISITOR", "namespace_id": "7301", "simple": { "limit": 240, "period": 60 } },
    { "name": "STARTS_PER_VISITOR", "namespace_id": "7302", "simple": { "limit": 5, "period": 60 } },
    { "name": "STARTS_GLOBAL", "namespace_id": "7303", "simple": { "limit": 60, "period": 60 } }
  ],
  "observability": { "enabled": true, "logs": { "invocation_logs": false } },
  "limits": { "cpu_ms": 100 }
}
```

What M6 changed or settled, and why:

- `compatibility_date` is 2026-12-01, not the session's date (the sketch said so): it is the newest
  date the runtime bundled with wrangler 4.171.0 supports (workerd 1.20261201.1 exports
  `compatibilityDate` 2026-12-01), so `wrangler dev` and the tests run on the date production uses.
  A later wrangler may move it.
- Under `scheduling_policy: "durable_object"` wrangler 4.171.0 accepts only `name`, `class_name`,
  `scheduling_policy`, `images`, `observability`, `ssh`, `authorized_keys` and `unsafe`: no
  `instance_type` and no `max_instances`. The one constant name of D2 is the cap, and the size is
  chosen at `start()` (`instance: "basic"`, D4). `build_context` is relative to the config file.
- The rate-limit namespace ids are strings the account owns; one namespace's counters are shared by
  every Worker that names it, so M9 checks that no other Worker on the account uses 7301 to 7303.
- `limits.cpu_ms` is 100, from `worker/test/cpu.test.ts`: the Worker's and the object's code over
  the fakes, in Node v26.3.1 on this machine, 1,000 runs of each kind after 100 to warm up. In the
  two recorded runs the dearest kind of warm request cost 0.469 ms (a hold) and 0.516 ms
  (`POST /shows`) of CPU on average, the first request of the process, which also compiles the code
  it runs, took 21.4 and 23.6 ms of wall time, and the slowest single run 15.3 and 23.7 ms. 100 ms
  is more than four times any of these, and caps a runaway invocation (the default is 30 s). The
  test fails if either config's limit is under 20 times the dearest mean, CPU or wall, or if the two
  differ.
  Windows counts a process's CPU time in ticks of about 15.6 ms (a first run's totals over 400 runs
  came in multiples of it), so only totals over many runs mean anything. All the numbers are in
  `TASKS.md` ("Verified in M6"); M9 compares them with the CPU time Cloudflare reports.
- `npx wrangler deploy --dry-run` (4 Dec 2026) stopped first on the missing `game/dist` (M10 builds
  it); with a stand-in there it stopped on "The Docker CLI is needed to build the configured image
  before deploying (even in dry-run mode) but could not be launched." A copy of the config without
  its `containers` block passed the dry run, so the bundle, the bindings, `exports`, `ratelimits`
  and `limits` validate; the `containers` block is first validated by M9's deploy from CI, which has
  Docker.

The location hint is a constant in `worker/src/engine-stub.ts`, next to the name, not a config
value: changing it after the object exists would have no effect (D35).

The public address will be `https://seat-rush.<account subdomain>.workers.dev`, the same subdomain
as the portfolio. M9 records the real one.

### Workflows (GitHub Actions, `ubuntu-24.04`)

| Workflow | Trigger | Does |
|---|---|---|
| `ci.yml` | push to `main`, pull request | As built in M7, two jobs: the engine's `./mvnw -B verify -Dseatrush.test.db=testcontainers` (Temurin 25 via `setup-java`, `postgres:18` pulled first), and the Worker's type check and Vitest tests with the scripts' `node --test` tests (Node 26.3.1); each ends with `scripts/ci-report.mjs` (below). Added in Step 2 (2026-12-09): the job `image`, which builds the native image with `scripts/build-image.sh` and runs `scripts/check-image.sh` (the checks inside the image, the port checks, `docker stop`, and one show played by `scripts/play.mjs`), and on a push to `main`, once all three jobs pass, the job `deploy`, which calls `deploy.yml`. The planned `image.yml` became that job, without M8b's measurement (dropped). To come with the game: its tests and build, and browser checks against the engine jar and a `postgres:18` service |
| `deploy.yml` | called by `ci.yml` on a push to `main`; by hand (input `live-run`) | As built in Step 2 (D28): deploys only if the push changed what is deployed or its message says `[live-check]`, and only with both repository secrets (else a notice, and it passes). Writes the placeholder page and its `_headers` to `game/dist`; `cloudflare/wrangler-action` v4.1.3 with wrangler 4.171.0 and `command: deploy`, which builds `engine/Dockerfile` with the repository root as context, pushes it to `registry.cloudflare.com` and uploads the Worker; `WRANGLER_SEND_METRICS=false`. Then, each as notices: the deploy's output, `wrangler containers list` and `wrangler containers images list`, `scripts/cleanup-images.mjs` (keeps the two newest engine images by build time, and the one the app runs) and `scripts/check-live.mjs` (headers, `/status`, a foreign `Origin`; no wake). With `[live-check]` or `live-run`, `scripts/live-run.mjs` plays one show and measures the stops (three wakes). Recording a live show for the replay is left to M14 (Step 4) |
| `load-test.yml` | by hand | Section 12 |

`native.yml`, a weekly `./mvnw -PnativeTest test` planned for M7, was dropped by the owner on
2026-12-09 to keep the project simple (D5).

`ci.yml` as built in M7:

- Each action is pinned to a full commit SHA, with its tag in a comment: `actions/checkout` v7.0.1,
  `actions/setup-java` v6.3.0, `actions/setup-node` v7.2.0 (found with `git ls-remote`; each was a
  lightweight tag on the same commit as its major tag). The workflow asks for `contents: read`
  only, and checks out without keeping the token.
- Without credentials, the public API refuses a job's log (tried on M7's first run, 2026-12-09:
  403, "Must have admin rights to Repository.") but gives anyone its annotations. So each job ends
  with `scripts/ci-report.mjs`, which reads the JUnit XML reports of Surefire, Failsafe, Vitest and
  `node --test` (and the Maven log and local repository) and prints as notices what `TASKS.md`
  records: each run's test counts, the `seatrush.test.db` the engine's reports recorded, the
  server's `SELECT version()`, that `PackagedJarIT` ran, the number of "Downloading from" lines, the
  repository each downloaded file came from (Maven's `_remote.repositories` records) and the
  containers Testcontainers started under each plugin run. A failed test, an empty run, a required
  class that did not run, another database, a download that does not name `central` and a Maven
  Central address, or a file recorded from another repository fails the step, with the first
  failed tests' messages as error annotations.
- Maven prints no "Downloading from" lines in CI: `setup-java` adds `-ntp` to `MAVEN_ARGS` unless
  its `show-download-progress` is `true` (its README at v6.3.0; the step "Maven before the build"
  shows `MAVEN_ARGS=[-ntp]`, and how many files `~/.m2/repository` holds before the build, so
  whether the cache was restored). Maven's records are the check instead: on M7's second run, which
  started with no file in `~/.m2/repository`, Maven recorded 798 downloaded files, each from
  `central`, the mirror that `.mvn/settings.xml` puts in front of every repository.
- `REPO_URL`, the repository the engineer view's code links are built from, is one constant in
  `shared/repo.ts`: `https://github.com/CheePheng/SeatRush`, the address the public API gives for
  the repository.

Not used: Workers Builds (open Docker bug, no Java, token lacks Containers), GHCR (unsupported),
Docker Hub (only under the deprecated policy).

Fallback, untested, only if GitHub Actions is unavailable: build the image with Jib (no Docker),
push it to `registry.cloudflare.com` with credentials from `wrangler containers registries
credentials --push`, put the digest-pinned reference in `images.engine.image`, and run `wrangler
deploy`. Test it once before relying on it.

### The owner's one-time actions (in the order they are needed)

| Milestone | Action |
|---|---|
| M7 | Create the GitHub repo, public if possible (free 4-CPU, 16 GB runners; required reviewers on environments with GitHub Free). Choose the licence and confirm the first push. |
| Step 2 (M9) | Create a Cloudflare API token for this account only: Account > Workers Scripts > Edit and Account > Containers > Edit. Add it and the account ID as the repository secrets `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` (no `production` environment and no approval since 2026-12-09, D28). |
| Step 2 (M9) | Before the first deploy, set blocking spending limits of $0.01 a month on Workers and on Durable Objects, and a $1 budget alert (decided 2026-12-09, Section 10). The location hint `apac` was confirmed the same day. |
| Step 2 (M9) | Read what only the dashboard shows: a search of the logs for the tester's IP address (the deploy run prints it), the container's CPU and memory metrics, the account's Durable Object duration from other apps, and the next day's billing page with the Containers usage. |
| M10 | Approve the invented names and the look (Section 15). They live in one copy file, so a change later is cheap. |
| M14 | Approve the production deploy of the game, a short live capacity check (a few scripted shows), and recording one live show for the replay. |
| M15 | Approve the portfolio entry and the portfolio deploy, and try the game on your own phone. |
| Only if needed | Add an SSH public key for `wrangler containers ssh`; approve a live load test (not planned). |

## 14. Unknowns and how they get settled

| Unknown | Settled in | How |
|---|---|---|
| Wake time on `basic` for the native image | M9 | The Durable Object's measured wakes on Cloudflare (`latestWakeMs`, `typicalWakeMs`). M8b's measurement in CI under a 1/4-CPU quota was dropped on 2026-12-09, and the JVM image was not built (D5). On a GitHub runner with no CPU limit, the native image answered ready 735 to 1,288 ms after `docker run` in Step 2's five runs that started it (2026-12-09 and 2026-12-10) |
| Whether native engine + PostgreSQL + 2 shows fit in 1 GiB | M9 | Cloudflare's metrics and the engine report's cgroup figures (Section 9). In CI under `--memory=1g` (no CPU limit), the container's peak (the cgroup's `memory.peak`, PostgreSQL included) was 176 MiB over start-up and one whole show, with 5.09 s of CPU (f874e7d, CI run 48497166156, 2026-12-10); two shows at once were not run. M4 measured one in-process show on the JVM here, not in a container: 85 MiB of heap in use at its peak, sampled every 20 ms, under G1 with a 7.9 GiB maximum heap (`TASKS.md`, "Verified in M4"); that includes uncollected garbage and leaves out the rest of the process and PostgreSQL |
| `availableProcessors()`, the GC chosen and carrier threads on a 1/4 vCPU | M9 | The engine logs them once at start, and its report carries them (`stats.runtime`, `RuntimeFacts`). Since M4 the start-up line exists (`EngineApplication.logRuntime`: processors, the virtual-thread scheduler's parallelism, the maximum heap, the collectors), and falls back to the property if the scheduler's management bean is missing. In the native image on a 4-CPU runner (2026-12-09): 4 processors, parallelism "2 (as set; the scheduler's bean is not available)", a 384 MiB maximum heap, and the collectors "unknown", because the missing bean blanked both facts. Since 2026-12-10 each fact is read on its own, and the native image reports its collectors as "young generation scavenger, complete scavenger", the Serial GC's (CI run 48497166156) |
| Whether `start()` accepts a custom size with a fractional `vcpu` (the API page says `memoryMib` and `diskMb` must be positive integers and says nothing about `vcpu`) | Not planned | `basic` is the only size since 2026-12-09 (D4); another size is the owner's decision |
| The exact token permissions for a container deploy | M9 | First deploy; add the permission an error names |
| Whether `wrangler dev` can reach `localhost:8080` and `8081`, or run containers without Docker | M6 | Settled 4 Dec 2026: `wrangler dev --help` (4.171.0) shows no switch for containers, and a container needs Docker. The dev config's Durable Object reached the dev engine's management port (8081) and its API (on 18080 here, since another program holds 8080), and `scripts/play.mjs` played whole shows through it (`TASKS.md`, "Verified in M6") |
| Exact wrangler keys (`exports`, `ratelimits`, `limits`, `build_context`, `observability.logs.invocation_logs`) | M6, M9 | M6 (4 Dec 2026): all checked against wrangler 4.171.0's schema; a dry run of the production config without its `containers` block passed, and with it needs Docker (Section 13). M9's first deploy validates the `containers` block |
| Whether other apps on the account use Containers or Durable Object duration | M9 | `wrangler containers list`; the billing page |
| Where the Durable Object landed | M9 | As built in Step 2: the object fetches `COLO_TRACE_URL` (`https://www.cloudflare.com/cdn-cgi/trace`), stores the `colo` line as `hostColo`, shown in `/status`, and asks at most once a minute until it knows (Section 5; best effort; else the round trip of `/status` from a phone in the hinted region) |
| Which remote address the engine sees for Durable Object traffic | M9 | The engine report's `stats.runtime.firstApiRequestFrom`, shown only if private, loopback or link-local (built in Step 2, since sessions see no container log); no design decision depends on it (D37) |
| Whether requests or alarms keep the container awake | M9 | Harmless by design (D23); M9's live run (`scripts/live-run.mjs`) polls `/engine/stats` and `/status` every 5 s after its show, as an open engineer view would, and checks the container stops within 7 minutes of the show's end |
| Base image digests for the GraalVM builder and PostgreSQL 18 | M8a (Step 2) | Settled 2026-12-09: both pinned by digest in `engine/Dockerfile` and listed in Section 9; the binary runs in the final image (CI's smoke test) |
| Native-image hints for Flyway, the JDBC driver, `JdbcClient` row mapping, `@Retryable` proxies, the management server on its own port and the second connector | M8a (Step 2) | Settled 2026-12-09 for what one show reaches: the native image built and played a whole show in CI (run 48319265308) after the two fixes in Section 9 (the connector's address, Flyway's migrations), with `@RegisterReflectionForBinding` added on the bank's payloads before any failure showed. Paths the show did not reach, such as refunds (it had none), have not run natively. The planning notes follow. The native smoke test when the container image is built (the weekly `nativeTest` planned from M7 was dropped by the owner on 2026-12-09, D5). M3 registered `db/bank/**` (Pretend Bank's migrations) itself; also to check: `@EnableResilientMethods`, the bank's hand-made Hikari pool, the JDK HTTP client, Jackson 3 on the records the bank and the engine exchange. On those records, after M3's review: Spring's AOT step (`spring-boot:process-aot`, run on the JVM here on 4 Dec) wrote reflection hints for the controllers' declared types only (`PretendBank.ChargeRequest`, `PretendBankController.ChargeAnswer` and `PayerCharges`, `BankCallback`), none for the `RestClient` payloads (`BankClient.ChargeBody`, `BankCharge`, `BankRefund`, `BankClient.PayerCharges`, `PretendBankOutbox.Event`) or the `ResponseEntity<?>` bodies (`PretendBankController.RefundAnswer`, `BankProblem`). Whether a native image then fails was not run (no GraalVM here); if it does, `@RegisterReflectionForBinding` on those types. Added in M5, also not run natively: the buyer tokens' `HmacSHA256` and `SecureRandom` (made at run time, in a bean), the engine report's actuator endpoint, and the management server's filter, registered through `META-INF/spring/...ManagementContextConfiguration.imports`; the API writes its answers from maps, not records |
| `/dev/shm` size, the user and signals in Cloudflare's VM | M9 | Checked on the first live wake, from the engine report's `stats.runtime.container` (Section 9); `mmap` shared memory and `tini` make the first two harmless. In CI's image (2026-12-09): PID 1 `tini`, PostgreSQL as `postgres`, `/dev/shm` 64 MiB (Docker's default), `mmap`, `synchronous_commit` off |
| Registry storage price and limit | M9 | `wrangler containers images list` and the billing page |
| zonky's Windows PostgreSQL 18 binaries on this machine | M1 | Settled 3 Dec 2026: PostgreSQL 18.7 (binaries 18.7.0, zonky 2.2.2) ran here, and the database tests pass |
| Tomcat connection defaults on Boot 4.2 | Not planned | M13 was dropped on 2026-12-09; Tomcat's defaults stay (Section 9) |
| How many shows run at once within targets | M14 | Step 4's capacity check on the live instance; the cap follows, and is 2 until then (D15; M8b was dropped) |
| Feel numbers: 360 waiting, 12 a second, 8 times, 1 to 4 s think time | M11 | Play-tests; tuned in `shared/show-settings.json` |
| Tabular figures in the two fonts | M10 | Inspect the font features; else fixed-width digit cells |
| One dot per buyer legible at 390 px | M10 | Screenshot; else "each dot = N buyers" |
| Reduced motion and `dvh` inside a cross-origin frame | M10, M14 | Browser checks in a cross-origin frame; a real phone |
| Whether `away` and `leave` with `keepalive` reach the server when a phone locks or a frame reloads | M11, M14 | Network log in the frame harness; a real phone |
| Rate Limiting binding price | M14 | The billing page after a week |
| Real CPU use while awake (worst cases assume full quota) | M9, M14 | Container metrics (`cpuTimeSec`); the engine report's cgroup CPU time (Section 9) |

Not pursued: CRaC (needs platform support; container snapshots keep only the disk, not a running
process, so they don't help start-up), Neon or another outside database (D6), jqwik (D29),
`@cloudflare/containers` (D3).

## 15. The game in brief

Only needed for game work. The full words are in Appendix A.

### The show and the look

- **Pocket Thunder** (band), live at **Ninefold Hall**, tonight, doors 8 pm. "Tonight" is the
  visitor's own date, printed on the ticket with the real time of purchase. Money is **coins**; the
  bank is **Pretend Bank**. Searches on 3 Dec 2026 found no band, venue or bank with these names.
  The owner approves them in M10.
- The hall: 432 seats in nine blocks (front, middle, back = rows A-F, G-L, M-R; left, centre, right
  = seats 1-8, 9-16, 17-24). 18 rows of 24, curving round the stage. One price: 48 coins.
- Colours: paper `#F3EEE4`, ink `#191714`, ink-2 `#5B544C`, and one spot colour, vermilion
  `#F0451A`, which only ever means "you" (your dot, your seat, your hold ring, the Paid once
  stamp). Buttons are solid ink with paper text. Vermilion is never used for small text on paper
  (3.26:1); ink on paper is 15.47:1, ink-2 on paper 6.45:1.
- Type: Big Shoulders (band name and big numbers, weight 800-900) and Atkinson Hyperlegible Next
  (everything you read, 17-20 px). Both OFL, self-hosted Latin WOFF2 subsets. If the owner finds
  Big Shoulders too narrow, the band name uses Atkinson Hyperlegible Next ExtraBold.
- One motif, the dot: a free seat is an ink ring, a taken seat a solid ink dot, yours vermilion.
  The first-screen poster art is the hall itself (432 rings fanning out from the stage), and it
  becomes the live seat map when the doors open.
- Square corners, 1.5 px ink rules, faint paper grain on the background only. The ticket is the one
  inverted object (ink card, paper type) and the only thing with a shadow.
- Not used: gradients, glass or blur, all-caps eyebrow labels, mono labels, dot-joined meta
  strings, card grids, emoji, confetti, any flash.

### First screen (390 x 844)

Top bar "Seat Rush" with the "For engineers" switch at the right (44 px hit area). The hall drawing.
"Pocket Thunder" (Big Shoulders 900, about 84 px), "Tonight at Ninefold Hall", "Get a seat before
3,000 bots do.", then one full-width 56 px ink button, **Join the queue**, in the lower third, and
"About a minute. No sign-up." It is complete with the engine asleep.

- Below 700 px of height the drawing shrinks to a band; below 520 px the page scrolls, with the
  button still in the first view.
- Landscape: drawing left, text and button right. Never a "rotate your phone" block.
- Desktop width (the portfolio's default): the hall spreads about 900 px wide behind a 420 px
  column; the band name grows to about 120 px.
- The early wake (D22) fires only when the portfolio frames the page, or after the first tap or key
  press.

### The flow (one action per screen, about 50 s)

| Time | Screen | The one action |
|---|---|---|
| 0:00 | First screen | Join the queue |
| 0:00-0:03 | Waiting room: "Doors open in 3, 2, 1", your dot among 360 bots (or the waking screen) | none |
| 0:03 | Doors open: the dots shuffle into a line; "You're number 184." | none |
| 0:04-0:19 | Queue: "183 ahead of you", "Your turn in about 15 seconds", the gate strip, bots behind you | Skip the wait (hidden under 3 s left) |
| 0:19 | Your turn: the live map, seats left, best seat ringed in vermilion | Take row F, seat 12 (if a bot gets there first, you get the next best) or tap a block, then a seat |
| 0:25 | Held: bottom sheet over the live map, "Held for you: 1:58" | Pay 48 coins (text button: Pick a different seat) |
| 0:27-0:31 | "Asking Pretend Bank…" until the engine answers (its 4 s bank timeout) | none |
| 0:31 | "Your bank timed out." The hall fills with ink; bots that tried your seat are counted live | Try again |
| 0:36 | "Paid. Charged 48 coins once, not twice." | Get your ticket |
| 0:39 | The ticket feeds up; the stub fills in from the end-of-show check | Play again (link: See how it works) |

About 35 s with Skip and about 65 s at worst (place 361, no skip). The turn and the hold each last
2:00, with a 0:30 warning and "More time" (+2:00, up to 10 times). No step asks you to type.

The signature moment is the hold: while the bank stalls, the hall fills with ink seat by seat from
the server's own changes, a thin ring pulses from your seat for each bot that tries it, and the
count updates. With reduced motion the seats change without movement and only the count changes.

### "For engineers"

- A switch at the top right of every screen; `#engineers` in the address opens it. On a phone it is
  a full-height `<dialog>` over the game, which keeps running; Close or Escape returns to the same
  moment. In frames 960 px or wider it is a side column.
- Sections: Right now (one sentence about what the server is doing at your step); the five
  promises, each with how it is kept, the test that checks it (linked) and this show's proof
  numbers; What runs where (Section 3); Live from the server; Latest load test; Staged on purpose;
  Read the code; footer.
- It works with the engine asleep: everything except the live numbers comes from the page.
- Live numbers come from the Durable Object's copy of the engine report, asked for every 5 s, and
  only while the visitor has a running show. Otherwise the view says when they were last updated.

### Frame, phone, motion and access

- In the portfolio's iframe (sandbox without `allow-modals`, top navigation or `web-share`): no
  `alert`, `confirm`, `prompt` or `print`; links open a new tab with `rel=noopener` and say so to
  screen readers; no Share button; no cookies or storage (the buyer token lives in memory, so a
  reload starts a new show, and the server ends the old one: one show per visitor); no autofocus or
  `scrollIntoView` on load; sized to the frame with `dvh`, from 320 x 480 up.
- Phone: every control at least 44 x 44 px; primary buttons 56 px; on the overview map only the
  blocks are targets; nothing needs hover, long-press, drag or pinch; safe-area insets,
  `theme-color #F3EEE4`, pinch-zoom allowed; no sound or vibration.
- Reduced motion: no moving crowd, rolling digits, shuffle, pulses or ticket feed; states swap
  instantly or with a 120 ms fade; the hold ring steps once a second. Nothing flashes in any mode.
- Keyboard: map blocks are buttons ("Front centre, 9 free"); inside a block, seats form a grid
  (arrows, Home, End, Enter); "Take row F, seat 12" means nobody has to use the map.
- Screen readers: one polite status region, throttled in the queue to every 10 s plus milestones;
  focus moves to the new heading at Your turn, the timeout and the ticket, always with
  `focus({ preventScroll: true })` so the portfolio page never scrolls; if Skip has focus when it
  hides (under 3 s left), focus moves to the queue heading first; the 0:30 warnings are alerts;
  seats are named "Row F, seat 12, free".
- Colour never works alone; focus is a 3 px ink ring with a 2 px paper gap; text zooms to 200%;
  `lang="en-GB"`; each step sets the page title.
- Time limits (D19): when the page is hidden (a locked phone, another app), the game sends
  `POST /away` with `keepalive` and stops polling; the visitor's own turn and hold pause, for up to
  3 minutes in all per show, and resume at the first poll after the page is visible. On `pagehide`
  the game sends `leave` with `keepalive`. What is claimed is WCAG 2.2.1's Extend option plus this
  pause, nothing more.
- Polling (D14): the page asks for news once a second while visible. Seat states apply as soon as
  an answer arrives, so the visitor's map is never staler than the last poll; movement (the queue,
  the crowd, the pulses) is replayed about one second behind the server's timestamps, so it looks
  continuous.
- When the box office is closed, the server is full, or the wake failed, the page offers a
  recorded real show (`results/replays/`, with its date), under a banner that says it is a
  recording.

### As built in Step 3 (2026-12-10, the static game, D39)

The section above was written for a live engine. The static game keeps its look, flow, words and
access rules, and departs from it where nothing runs behind the page (`TASKS.md`, Step 3, has the
checks and numbers):

- The show runs in the page: `game/src/model/` plays the queue, the gate, the bots, the holds,
  Pretend Bank and the end-of-show check by the rules of 6.1 to 6.6 and Section 8, with the
  numbers of `shared/show-settings.json`. There is no polling, waking, away or leave call, no
  replay of recorded shows and no box-office or limit screen.
- "For engineers" became a short "How it works" panel (`TASKS.md`, 2026-12-09): this show runs in
  your browser; the Java engine is tested and built on GitHub, where it plays a whole show on every
  push; that show's numbers with its date, commit and link (from `scripts/ci-show.mjs`, never
  typed in); the five promises; what is staged; the code. It is a full-height sheet on phones and
  a 480 px column from 960 px, and not a modal `<dialog>`: the game behind it is made `inert`, and
  Escape or Close gives focus back to what opened it.
- Hidden page: the whole show pauses, not only the visitor's turn and hold, and with no 3-minute
  limit: nothing runs anywhere else, so there is nothing to bound.
- Words: the copy deck's lines that spoke of a live server now say what is true here. "Everyone
  else in line is a bot run by the server" lost "run by the server"; the staged timeout says "what
  happens next follows the booking engine's rules" instead of "the real server at work"; the bug
  lines end "That's a bug." The link preview no longer claims a live Java server.
- The queue is drawn as a snake of barrier lanes (12 of 29 at 390 px), one dot per buyer, so that
  each step forward is to the next spot: in rows that wrapped, dots streaked across the grid. The
  dots are drawn on a canvas by one animation loop: as SVG circles with a CSS transition each, they
  saturated a CPU slowed 4 times (the play-tests, `TASKS.md` Step 3).
- Seats fill with ink at once, with no fade: a fill transition was almost always running while
  bots bought, so the whole hall repainted every frame. They still fill seat by seat.
- The feel numbers stay as planned (360 waiting at the doors, 12 a second, Skip at 8 times):
  five play-tests on 2026-12-10 measured Join to ticket at 23 to 49 s and Join to the stub's
  result at 33 to 52 s, inside this section's 35, 50 and 65 s. The stub waits for the show to
  sell out, so an early place waits there longest (23 s at place 120); it says "Still selling…
  N seats left." while it waits.
- The visitor's map redraws about 10 times a second from the model, so a suggested seat is rarely
  stale; the next-best fallback is still there for when it is.
- The big numbers stay in Big Shoulders though it has no tabular figures: each stands alone,
  left-aligned, so a change of width moves nothing else.
- `?seed=<n>` fixes the bots' plans; `?test` adds the hooks the browser checks use to reach the end
  screens (`window.seatRush`). Neither is linked from the page.

### As built in Step 4 (2026-12-11, the static game online)

- The game is served by an assets-only Worker, `seat-rush`, at
  https://seat-rush.doctorwilddoctorwild.workers.dev. `wrangler.jsonc` names `game/dist` and nothing
  else, so no Worker script runs and nothing is billed. It is deployed from the owner's machine
  (`npm run build` in `game/`, then `npx wrangler deploy` with `WRANGLER_SEND_METRICS=false`), not
  by CI. The live engine's config, shelved, is `wrangler.live.jsonc`, under the same name; the
  shelved `deploy.yml` passes it with `-c`.
- `game/dist/_headers` (from `worker/headers.template`) gives every response the CSP, with
  `frame-ancestors 'self' https://portfolio.doctorwilddoctorwild.workers.dev`, and the hashed files
  a year's cache. `npm run check:live` in `game/` compares the live headers and files with the
  build, plays to the ticket there (under `?test`), and checks that another site's frame is refused.
- The game lives in the portfolio (the owner's call, 2026-12-11): visitors play it in the portfolio's
  viewer, which frames this address. Opened on its own address, outside any frame, `game/src/main.tsx`
  sends the visitor to the entry, https://portfolio.doctorwilddoctorwild.workers.dev/#/integrations/seat-rush,
  with `location.replace`, before anything renders; other addresses (local runs) and `?test` (the
  checks) are left alone. A forward in `_headers` or `_redirects` could not tell the viewer's frame
  from a visitor's tab, so it is done in the page. `npm run check:portfolio` checks a visitor's first
  screen and a whole game inside the viewer.

## 16. Sources

Checked by the research on 3 Dec 2026, and some again by the review the same day; dates are the
pages' own. Re-check a source before relying on it for a new decision.

Cloudflare and GitHub:

- Containers GA, 13 Apr 2026: https://developers.cloudflare.com/changelog/post/2026-04-13-containers-sandbox-ga/
- Scheduling policies (`durable_object`; `default` deprecated; no `max_instances`; image rules),
  24 Nov 2026: https://developers.cloudflare.com/containers/configuration/scheduling-policy/
- `durable_object` policy beta, 30 Sep 2026: https://developers.cloudflare.com/changelog/post/2026-09-30-durable-object-scheduling-policy/
- Get started template, 19 Nov 2026: https://developers.cloudflare.com/containers/get-started/
- Durable Object container API (`start()` options, `monitor()`, `setInactivityTimeout()`,
  `getTcpPort()`), 30 Nov 2026: https://developers.cloudflare.com/containers/api/durable-object-container/
- Migrating off `@cloudflare/containers`, 9 Nov 2026: https://developers.cloudflare.com/containers/guides/migrate-to-durable-object-container-api/
- `Container` class maintained to 31 Dec 2026, 30 Sep 2026: https://blog.cloudflare.com/faster-agent-sandboxes/
- Image management and deploys (Docker needed only to build), 30 Nov and 22 Sep 2026:
  https://developers.cloudflare.com/containers/guides/image-management/ and https://developers.cloudflare.com/containers/guides/deploy/
- Local development needs Docker, 24 Nov 2026: https://developers.cloudflare.com/containers/guides/local-dev/
- Limits and instance types, 30 Nov 2026: https://developers.cloudflare.com/containers/platform/limits/
- Containers pricing (CPU on active use; egress tiers), 13 Nov 2026: https://developers.cloudflare.com/containers/pricing/
- Architecture and FAQ (cold starts, ephemeral disk, no maximum runtime), 24 Nov 2026:
  https://developers.cloudflare.com/containers/concepts/architecture/ and https://developers.cloudflare.com/containers/faq/
- Workers pricing ($0.30 per million requests past 10 million; static assets free), 18 Nov 2026:
  https://developers.cloudflare.com/workers/platform/pricing/
- Durable Objects pricing (duration on 128 MB, 400,000 GB-s included; alarms are requests;
  pending I/O keeps an object in memory), 13 Nov 2026: https://developers.cloudflare.com/durable-objects/platform/pricing/
- Durable Object location hints (only the first `get()` honours one; objects don't move):
  https://developers.cloudflare.com/durable-objects/reference/data-location/
- Durable Object alarms (up to 6 retries, then none until the next `setAlarm()`), 18 Nov 2026:
  https://developers.cloudflare.com/durable-objects/api/alarms/
- Rate Limiting binding, 12 Nov 2026: https://developers.cloudflare.com/workers/runtime-apis/bindings/rate-limit/
- Spend limits (Workers and Durable Objects; block or alert; account-wide per billing period),
  13 Nov 2026: https://developers.cloudflare.com/changelog/post/2026-11-13-spend-management/
- Workers Logs (`invocation_logs`, 7-day retention): https://developers.cloudflare.com/workers/observability/logs/workers-logs/
- Wrangler configuration (`images.<name>.build_context` defaults to the Dockerfile's folder;
  `compatibility_date` required): https://developers.cloudflare.com/workers/wrangler/configuration/
- Observability pricing, 11 Nov 2026: https://developers.cloudflare.com/observability/pricing/
- `wrangler containers` commands: https://developers.cloudflare.com/workers/wrangler/commands/containers/
- Workers Builds Docker bug (open): https://github.com/cloudflare/developer-platform/issues/137
- Token permissions that worked for container deploys (third-party, Sep 2026):
  https://github.com/jasonkolodziej/anemoi/pull/174 and https://github.com/info-rbp/ProInspect-Booking-Portal-Application/pull/6
- GitHub runner image (Docker 28, Java 25.0.5, Maven 3.10.2), 22 Nov 2026:
  https://github.com/actions/runner-images/blob/main/images/ubuntu/Ubuntu2404-Readme.md
- GitHub-hosted runner sizes: https://docs.github.com/en/actions/reference/runners/github-hosted-runners

Java and PostgreSQL:

- Spring Boot 4.2.0, 19 Nov 2026: https://spring.io/blog/2026/11/19/spring-boot-4-2-0-available-now/
- Boot 4.2 requirements and managed versions: https://docs.spring.io/spring-boot/system-requirements.html and
  https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html
- Actuator on a separate management port: https://docs.spring.io/spring-boot/reference/actuator/monitoring.html
- Temurin 25 for Windows and checksums: https://api.adoptium.net/v3/assets/latest/25/hotspot?os=windows&architecture=x64&image_type=jdk
  and https://adoptium.net/installation/ci-scripts/
- Maven 3.10.2 and the Wrapper: https://maven.apache.org/download.cgi and https://maven.apache.org/wrapper/
- AOT cache in Boot: https://docs.spring.io/spring-boot/reference/packaging/aot-cache.html
- Native images in Boot 4.2: https://docs.spring.io/spring-boot/how-to/native-image/developing-your-first-application.html
- GraalVM Community releases: https://www.graalvm.org/release-calendar/
- Start-up benchmarks (2 vCPU), 12 Oct 2026: https://ankurm.com/spring-boot-jdk-aot-cache-jep-514-515-startup-benchmarks/;
  Paketo, 4 May 2026: https://blog.paketo.io/posts/spring-boot-performance/; start-up against CPU
  limits, 2023: https://piotrminkowski.com/?p=14406
- JDK 25 GC ergonomics: https://docs.oracle.com/en/java/javase/25/gctuning/ergonomics.html
- Virtual threads in Boot: https://docs.spring.io/spring-boot/reference/features/spring-application.html
- `@Retryable` and `@ConcurrencyLimit`: https://docs.spring.io/spring-framework/reference/core/resilience.html
- PostgreSQL isolation and `SKIP LOCKED`: https://www.postgresql.org/docs/current/transaction-iso.html and
  https://www.postgresql.org/docs/current/sql-select.html
- Idempotency-Key header, draft -09, 21 Nov 2026: https://datatracker.ietf.org/doc/draft-ietf-httpapi-idempotency-key-header/
- Idempotency design background, 2017: https://brandur.org/idempotency-keys
- Single-writer design (LMAX), 2011: https://martinfowler.com/articles/lmax.html
- zonky embedded-postgres: https://github.com/zonkyio/embedded-postgres
- Testcontainers PostgreSQL: https://java.testcontainers.org/modules/databases/postgres/
- jqwik release notes: https://jqwik.net/release-notes.html

The game:

- The portfolio's viewer sandbox and phone frame: the portfolio repo's `src/showcase/SiteViewer.tsx`
  (read 3 Dec 2026). Its library cards (`src/showcase/LibraryCard.tsx`) load live previews on
  hover, so Seat Rush is listed under Integrations only, which shows static thumbnails.
- Sandboxed iframes: https://developer.mozilla.org/en-US/docs/Web/HTML/Reference/Elements/iframe
- Safari blocks third-party cookies: https://webkit.org/tracking-prevention/
- Shuffling a pre-queue at event start: https://blog.cloudflare.com/waiting-room-event-scheduling/
- WCAG 2.2 and Timing Adjustable: https://www.w3.org/TR/WCAG22/ and
  https://www.w3.org/WAI/WCAG22/Understanding/timing-adjustable.html
- Fonts: https://github.com/xotypeco/big_shoulders and Atkinson Hyperlegible Next on Google Fonts (OFL)

## Appendix A. Copy deck

From the game research, with every `[confirm]` settled by this design. `{Braces}` are filled from
the server, the Durable Object or `shared/show-settings.json`. British spelling, sentence case,
timers as m:ss. Lines marked *(new)* were added by this design, and *(review)* by its revision.
All copy lives in one file in the game, so names can change in one place.

### Everywhere

- Seat Rush: get a seat before the bots do *(tab title)*
- A one-minute ticket rush. Queue with 3,000 bots, pick a seat, survive a bank timeout and leave
  with a ticket. A live Java server keeps it fair. *(link preview)*
- Seat Rush
- For engineers
- Seat Rush needs JavaScript to run.

### First screen

- Pocket Thunder
- Tonight at Ninefold Hall
- Get a seat before {3,000} bots do.
- Join the queue
- About a minute. No sign-up.
- The hall: {432} seats in nine blocks facing the stage. *(drawing alt text)*

### Waking and limits

- Waking up the ticket server…
- {4} seconds
- It sleeps when no one is playing, so it costs nothing while idle. It usually wakes in about {N}
  seconds. *(second sentence only when a measured wake exists)*
- While you wait, here's what it promises:
- A fair queue. Nobody can push in.
- An honest wait time.
- Your seat is held while you pay.
- You're charged once, even if the bank times out.
- No seat is ever sold twice.
- Ready.
- Still waking. That's slower than usual.
- The ticket server didn't wake up.
- Try again
- See how it works
- Watch a recorded show *(review; only once a recording exists)*
- A recording of a real show on {3 Dec 2026}. Nothing here is live. *(review; banner)*
- The ticket server is already running {2} shows, the most it runs at once. Trying again in {30}
  seconds. *(review; replaces a start-time estimate the server had no basis for)*
- The ticket server is restarting. Trying again in {30} seconds. *(review; `engine_restarting`)*
- That's {10} shows this hour, the most the server runs for one visitor. The next one is free in
  {12} minutes.
- That's {30} minutes of shows today, the most the server runs for one visitor. You can play again
  after {8:00 am}. *(review; `visitor_daily_limit`, the visitor's local time)*
- You're offline. Seat Rush needs the internet to reach its ticket server.
- The box office has closed for today. *(new)*
- The ticket server runs for {45} minutes a day to keep its bill small. It opens again at
  {8:00 am}. *(new; the visitor's local time; hours became minutes on 2026-12-09, D24)*

### Waiting room and doors

- Doors open in
- {3}
- {360} bots are waiting with you.
- Doors open!
- You're number {184}.
- Everyone already waiting got a random place, so being fast didn't help the bots.

### Queue

- {183}
- ahead of you
- Your turn in about {15} seconds
- Worked out from how fast the line is moving right now. *(`estimateBasis: measured`)*
- Worked out from the gate's speed: {12} buyers a second. *(review; `gate_rate`, before the line
  has moved for 2 seconds)*
- Can't estimate right now: the line is waiting for seats to free up. *(review; `none`)*
- {2,416} bots behind you, and counting.
- Everyone else in line is a bot run by the server. Same rules as you.
- Skip the wait
- Fast-forwards the queue. You keep your place.
- Fast-forwarding…
- You're next.
- You're first in line.
- There may be no seats left by your turn. *(new; when `likelySoldOutBeforeYou`)*

### Your turn

- Your turn. Pick a seat.
- {212} seats left
- Stage
- Front left / Front centre / Front right / Middle left / Middle centre / Middle right / Back left /
  Back centre / Back right
- {Front centre}, {9} free
- Free / Taken / Yours
- Take row {F}, seat {12}
- Best seat left. Or tap a block to choose.
- Back to the whole hall
- A bot got row {F}, seat {12} first, so you got row {F}, seat {14}. *(review; `fellBack`)*
- A bot got row {F}, seat {12} first. Next best: row {F}, seat {14}. *(a seat picked on the map)*
- Just taken. Pick another.
- Still there? Your turn ends in {0:30}.
- More time
- Your turn ran out, so your place went to the next buyer. The bots get the same rule.
- Sold out. Every seat went before your turn.
- Play again

### Held

- Row {F}, seat {12}
- {Front centre}
- 48 coins
- Held for you: {1:58}
- Pay 48 coins
- Pretend Bank. Pretend money.
- Pick a different seat
- Your hold ends in {0:30}.
- Your hold ran out, so the seat went back on sale.
- Pick another seat
- Your hold ran out, so the seat went back on sale. Your payment has been refunded. *(review;
  `refund.status: refunded`)*
- Your hold ran out, so the seat went back on sale. Your payment will be refunded in a moment.
  *(review; `will_refund`; the screen changes to the line above when the state shows the refund)*

### Paying and the timeout

- Asking Pretend Bank…
- Your bank timed out.
- Pretend Bank didn't answer in time.
- Your seat is still held: {1:54}
- {14} bots have tried to take it. / No bot has tried for it yet.
- Try again
- You won't pay twice. We caused this timeout on purpose; what happens next is the real server at
  work. *(`staged: true`)*
- You won't pay twice. This timeout wasn't staged: the server was slow. Trying again works the
  same way. *(review; `staged: false`)*
- Checking with Pretend Bank…
- Paid.
- Charged 48 coins once, not twice.
- Your first try did reach the bank. Its answer came back too late, so the retry found that payment
  instead of making a new one. *(`settledBy: retry` with `retryFoundCharge: true`; review: the
  answer was late, not lost)*
- Your first try didn't go through, so the retry made the payment. You were charged once. *(M3's
  second review; `settledBy: retry` with `retryFoundCharge: false`, after a `bank_error`)*
- Pretend Bank sent word that your first try went through, so trying again just fetched your
  ticket. *(review; `settledBy: callback` after Try again)*
- Pretend Bank confirmed your first try, so you didn't need to try again. *(review; `callback`
  while the visitor waited)*
- The server checked with Pretend Bank and found your first try had gone through. *(review;
  `settledBy: reconciler`)*
- {37} bots tried for your seat while you paid. It stayed yours. / No bot tried for your seat this
  time.
- Get your ticket

### Ticket

- Pocket Thunder
- Ninefold Hall
- Tonight, {Thu 3 Dec 2026}. Doors 8 pm.
- Row {F} / Seat {12} / {Front centre}
- Admit one
- Paid once *(stamp)*
- Ticket {7Q4-F12}
- Bought at {14:52}

### Result (on the stub)

- Still selling… {23} seats left.
- {432} seats sold in {46} seconds. *(wall-clock time, `durationWallMs`)*
- None sold twice. *(only when the check found no second ticket refused and no seat record that
  disagrees with its ticket)*
- Your wait: we said {15.0} seconds, it took {17.1}.
- Variants:
  - {430} of {432} seats sold in 3 minutes.
  - {432} seats sold in {31} seconds, part of it fast-forwarded. *(review; after Skip)*
  - Your wait in queue time: we said {15.0} seconds, it took {17.1}. *(after Skip)*
  - You didn't have to wait.
  - We couldn't estimate your wait. *(review; no estimate)*
  - The database refused {1} second ticket for a seat. That's a bug in the first safeguard, and
    the server has logged it. *(review)*
  - {1} seat's record doesn't match its ticket. That's a bug, and the server has logged it.
    *(review)*
  - {1} buyer was charged twice. That's a bug, and the server has logged it. *(new; since M3's
    second review `chargedTwice` counts buyers with two or more charges, so this is true)*
  - {1} charge has neither a ticket nor a refund. That's a bug, and the server has logged it. *(M3's
    second review; `chargesWithoutTicketOrRefund`, which the old `chargedTwice` partly covered)*
  - {1} ticket doesn't have exactly one payment behind it. That's a bug, and the server has
    logged it. *(review)*
  - The double-sale check didn't finish, so we can't say.
- Play again
- See how it works

### Problems

- Lost touch with the ticket server. Trying again…
- Your seat stays held until {14:54}.
- The ticket server hit a problem and stopped this show.
- Your show ended while you were away. *(new; `quiet`)*
- This show ended because a new one started on your connection. *(review; `replaced`)*
- The ticket server reached its time limit for today and stopped this show. *(review; budget stop)*
- Error {id} *(engineer view only)*

### Screen reader only

- Doors open. You're number {184}. Your turn in about {15} seconds.
- {100} ahead of you. About {8} seconds.
- Your turn. Suggested seat: row {F}, seat {12}.
- Row {F}, seat {12} is held for you for 2 minutes.
- Paid. Charged 48 coins once.
- Your ticket: Pocket Thunder at Ninefold Hall, tonight. Row {F}, seat {12}. Paid once.
- {432} seats sold in {46} seconds. None sold twice. Your wait: we said {15} seconds, it took {17}.
- (opens in a new tab)

### For engineers

- How Seat Rush works
- The game runs in your browser. Every decision about the queue, the seats and the payments is made
  by a Java server, and every number about your show comes from it. *(changed from "every number
  here": the wake time and the load test come from elsewhere and are labelled)*

Right now:

- The server is asleep. It wakes when someone plays.
- The server is starting up.
- The server is restarting. It will take new shows in a moment. *(review)*
- Your show has {432} seats and {3,000} bots. The doors open in a moment.
- You're in the queue. Your wait is your place in line divided by how fast buyers are leaving it.
- You and {38} bots are picking seats right now. When two go for the same seat, only one gets it.
- Your seat is held. Your payment carries a one-time key, so trying again can't charge you twice.
- Your show is over. These are its numbers.
- This is a recording of a show on {3 Dec 2026}. Its numbers are that show's. *(review)*

Promises, and how they're kept:

- A fair queue. Nobody can push in, and being fast before the doors open doesn't help.
  - How it's kept: Everyone in the waiting room gets a random place when the doors open; after
    that it's first come, first served. Each buyer holds one place, and the gate only lets someone
    in while there are more free seats than buyers choosing.
  - This show: {3,001} buyers queued. Rechecked in the database after the show: {0} let in out of
    order. *(review: recomputed from places and admission order, not the gate's own count)*
- An honest wait time. The wait you see is worked out, not made up.
  - How it's kept: Your place divided by how many buyers left the queue per second over the last
    {10} seconds. Every buyer's first estimate is saved and compared with their real wait.
  - This show: half the estimates were within {1.8} seconds, and 9 in 10 within {4.0}. Waits that
    were fast-forwarded are counted apart: half within {6.1} seconds. *(review)*
- Your seat is held while you pay. Once you take a seat, nobody else can buy it for 2 minutes.
  - How it's kept: A hold is one database update that only succeeds if the seat is free or its
    hold has run out. Holds that run out go back on sale.
  - This show: bots tried held seats {612} times and got none of them.
- You're charged once. If the bank's answer comes back too late and you try again, you aren't
  charged again.
  - How it's kept: Each payment gets a key when you first press Pay. A retry sends the same key,
    and Pretend Bank returns the first result for that key instead of charging again. The database
    allows one payment per hold, and every way a payment can finish goes through one locked step.
  - This show: {214} payments retried. Charged twice: {0}. Charges with neither a ticket nor a
    refund: {0}. Tickets without exactly one payment behind them: {0}. All three come from
    comparing the bank's records with the server's. *(review; the second count added after M3's
    second review)*
- No seat is sold twice. Two buyers can't end up with the same seat.
  - How it's kept: A seat moves from free to held to sold only in a single database update that
    checks its current state, and the database refuses a second ticket for the same seat. After
    every show the server checks every sold seat against its ticket.
  - This show: buyers tried a seat someone already had {4,212} times, and at least {37} times two
    went for the same seat at the same moment. The database had to refuse a second ticket {0}
    times. Seats whose record and ticket disagree: {0}. *(review: "at once" was not what the old
    count measured)*
  - The database can't store two tickets for one seat, so counting them would prove nothing. We
    count how often it had to refuse one. *(review)*
- Checked by {test name} *(link; each number links to the test that shows it can be non-zero on a
  broken path)*

What runs where:

- Your browser: the screens and the animation. It shows what the server says and decides
  nothing. While you play, it asks the server for news about once a second. *(review: was twice)*
- Cloudflare Worker: sends you this page, turns away requests that break the rules, and passes the
  rest on. *(review)*
- Cloudflare Durable Object: one small program that wakes the Java server and puts it to sleep,
  keeps the daily time limit and the per-visitor limits, and passes your requests to the server.
  *(review)*
- Cloudflare Container: Java 25, compiled ahead of time (GraalVM native image), and Spring Boot.
  The queue, seat holds, payments, the bots and Pretend Bank run here. *(review; says "on the JVM"
  if D5 falls back)*
- Pretend Bank: a fake bank inside the same Java server, on a port only the server itself can
  reach. The server calls it over HTTP and stops waiting after 4 seconds. *(new)*
- Database: PostgreSQL 18, inside the same container. Each wake starts with an empty database, and
  nothing is kept after the server sleeps, so it doesn't wait for each write to reach the disk.
  The guarantees come from its locks and rules, not from surviving a crash. *(review)*
- The Java server sleeps {5} minutes after the last show ends and wakes in about {N} seconds (the
  middle of its last {20} wakes, latest {date}).
- It runs on a {basic} instance: {a quarter} of a processor and {1 GiB} of memory. Java sees {1}
  processor and uses the {Serial} garbage collector. *(new; from the engine's start-up log)*
- Limits that keep the bill bounded: 1 container, at most {2} shows at once and one per visitor,
  {10} shows an hour and {30} minutes a day per visitor, bots stop within 3 minutes, the server
  sleeps {5} minutes after the last show, and it runs for {45} minutes a day at most. *(changed:
  "every show ends within 3 minutes" is untrue once a visitor asks for more time)*

Live from the server:

- Server: awake for {3} minutes / Server: asleep / Server: waking up / Server: restarting
- This show: In the queue {1,204} / Seats sold {388} of {432} / Tried a taken seat {4,212} / Same
  seat, same moment {37} / Payments retried {214} / Second tickets refused {0} *(review)*
- Since the server woke: {6} shows, {18,006} buyers, {0} second tickets refused. *(review)*
- Shows running now: {2}
- Speed: 95 in 100 seat requests answered within {12} ms, measured inside the server.
- Updated {4} seconds ago.
- Live numbers pause when you have no show running. *(review)*

Latest load test:

- Not run yet.
- {date}, on a GitHub runner, with the server held to {a quarter} of a processor and {1 GiB}:
  {2,000} buyers for {432} seats in {2 min 10 s}. Second tickets refused: {0}. Charged twice: {0}.
  95 in 100 seat requests answered within {18} ms; polls are measured apart. *(review)*
- The test ran on the same machine as the server, outside its limits. It was built from the same
  code as the live server, not the same build. *(review)*
- Raw results
- Run it yourself

Staged on purpose:

- Your first payment always times out. Pretend Bank takes the money, then holds back its answer
  until the server has stopped waiting. The retry and the single charge are the real server code.
  If a payment times out without being staged, the page says so. *(review: last sentence)*
- Pretend Bank sends each message twice, a few seconds apart, and sends its message about a late
  payment 10 seconds after its late answer, so your retry usually gets there first. *(review)*
- The bots are simulated buyers. They follow the same rules as you and go through the same booking
  code, without the network. Each one waits {1 to 4} seconds before choosing, prefers seats near
  the stage, and {8 in 100} have a payment time out and retry.
- Bots see the seat map about a second late, as a real app would, which is why they often go for
  seats already taken. Your map is about as fresh: it updates once a second. If your suggested seat
  goes first, the server gives you the next best in the same request. *(new; review: last two
  sentences; "about" for "up to" after M4's third review, Section 8)*
- This show's seed is {81273}. It fixes the bots' plans, not who wins each race, so the same seed
  won't replay a show exactly. *(new)*

Read the code:

- The whole project on GitHub / The queue / Seat holds / Payments and Pretend Bank / The
  double-sale check / The bots / The load test / Tests for the five promises
- Close
- An independent, open-source project. The band, the hall, the bank and the bots are made up. No
  real money changes hands.

## Review notes

A design review on 3 Dec 2026 raised four must-fix issues and sixteen others. The four must-fix
issues are resolved above: one `settle()` for every path that finishes a payment (D36, 6.4);
`show_id` on every statement that uses `:now`, checked by a test (D10, 6.3); separate ports, so
nothing depends on the address container traffic comes from (D37, Section 9); and idleness decided
by the engine, with status and stats requests never counting (D23). The other issues were adopted
as the review proposed, except for these, kept for the reasons given:

- **Rate limits keyed by buyer token** (so that two people behind one office address don't share a
  limit): not adopted. With one running show per visitor (D15), one address has at most one show,
  which polls about 60 times a minute against a limit of 240. Keys taken from tokens would also
  give every forged token a fresh bucket and let a flood through to the Durable Object and the
  engine. The cost of the rule: two people on one network can't play at the same moment.
- **Keeping the buyer token in sessionStorage so a reload resumes the show**: not adopted. The page
  promises no storage. One show per visitor, plus `leave` on `pagehide`, frees the slot instead; a
  reload starts a new show, as before.
- **Long polling**: not adopted. A request held open keeps the Durable Object billed for duration
  and holds a connection through two proxies. Polling once a second halves the requests instead.
- **Resolving the suggested seat on the server**: adopted only for the "Take row F, seat 12" button
  (`fallback: "next_best"`). A seat picked on the map is taken exactly as picked, and bots keep
  their one-second-old snapshot, so their races stay real.
- **The load test's machine**: the engine runs under the live limits (`--cpus=0.25
  --memory=1g`) rather than unthrottled with a label, so the number describes the live size. The
  deployed binary is a separate build of the same commit and Dockerfile; the page says so rather
  than calling it the tested image. Deploying the tested image by digest is listed under Later in
  `TASKS.md`.
- **The continuous-uptime cap**: adopted at 45 minutes, as a drain rather than a hard stop, so it
  never cuts a show short; the hard stop belongs to the daily budget. The 10-minute rule of D23
  also stops an engine that wrongly reports a running show.
- **Request floods**: no guard in this design bounds them, as the review says. Blocking spend
  limits (account-wide), a separate account, or alerts only is the owner's choice in M9; Section
  10 recommends blocking limits.
