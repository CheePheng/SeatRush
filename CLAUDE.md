# CLAUDE.md

Guidance for Claude Code sessions working on Seat Rush.

## Start here

0. If `.tools/HANDOVER.md` exists (local, gitignored), read it first: an interrupted build left it,
   and it says where to pick up.
1. Read `TASKS.md`: status, decisions, what is verified and what is next.
2. Read `ARCHITECTURE.md` once it exists: the design and the reasons behind it.
3. Keep both up to date as you work. Future sessions depend on them.
4. `.private/` (gitignored) holds the owner's private notes. Read `.private/NOTES.md` for why this
   project exists. Never copy anything from `.private/` into a tracked file.

## What this project is

Seat Rush is a one-minute concert-ticket rush you play on your phone. A sell-out show opens; you
join a queue with thousands of bot buyers, pick a seat, survive a payment that times out, and end
with a ticket. Behind the game, a Java booking engine (Java 25, Spring Boot) queues buyers fairly,
gives an honest wait estimate, holds a seat while a payment is retried, takes every payment exactly
once, and never sells a seat twice. The engine runs live; the game talks to it.

It is an independent, open-source showcase project. Public-facing docs and pages describe it as
that, and nothing else.

## Hard rules

- No real artists, bands, venues, promoters, ticketing sites, banks, card schemes or payment
  brands, in names, copy, images or data. Everything is invented and looks invented.
- Every number the page or the README publishes (seats sold, double sales, wait-estimate error,
  load-test results) comes from a real run, with its date, and for load tests the machine it ran
  on. Never fabricate, round up or hand-edit a result. If something has not been run, say so.
- Say what runs where. The page must not claim more than is true (for example, which parts run in
  the browser and which on the Java server).
- Keep personal context out of tracked files: no private notes, conversations, personal details or
  other projects' private facts. Those live in `.private/`.
- Ask the owner before: deploying anything publicly other than Seat Rush itself, any spend
  beyond what is approved below, creating or publishing a GitHub repo (the owner creates repos),
  adding or changing secrets, and force pushes. Seat Rush's own deploys to Cloudflare and normal
  pushes to `main` need no asking (2026-12-09).

## Decisions by the owner (2026-12-03)

- Build Seat Rush (Java with Spring Boot), chosen from three researched options.
- Run the Spring Boot engine live on Cloudflare Containers. The Cloudflare account has been on
  Workers Paid ($5 a month) since 2026-09-06, and the owner confirmed the subscription on
  2026-12-03, so no plan change is needed. On Workers Paid, use past the included amounts is billed
  instead of refused, so this project keeps its own usage bounded (container instances, sleep
  after idle, request limits) and uses no Workers AI. The other apps on the account cap their
  own daily Workers AI use (audited 2026-12-03: 2,500 + 2,000 + 1,500 + 1,000 neurons, plus one
  app with its own hard cap), inside the free 10,000 a day.
- The game must be friendly to a first-time, non-technical visitor: one obvious action per
  screen, portrait phone first, plain words, technical detail behind a "For engineers" switch,
  reduced motion respected, no sign-up, and it must work inside an iframe on the owner's portfolio
  (https://portfolio.doctorwilddoctorwild.workers.dev), so its CSP `frame-ancestors` must allow
  that origin.

## Decisions by the owner (2026-12-09)

- Seat Rush costs nothing past the $5 Workers Paid plan: no other spend is approved. It stays
  inside the plan's included amounts, with blocking spending limits on Workers and Durable
  Objects and a budget alert (TASKS.md, "Owner decisions before M9's deploy").
- The rest of the plan is simpler: three steps, each one builder session, with no separate
  review agents (TASKS.md, "The rest, re-planned").

## Environment (Windows dev machine)

- No Docker, no WSL, no system JDK or Maven. A portable JDK lives in `.tools/` (gitignored) once
  installed; use the Maven or Gradle wrapper. Anything that needs Docker (building container
  images, Testcontainers) runs in CI or through a documented alternative.
- Node 26 and npm are installed; wrangler is used through npm.
- When a script must wait for a local server, check readiness with Node (`fetch`, setting
  `process.exitCode`, never calling `process.exit()` inside the promise); `curl` cannot reach
  localhost from background shells here, and `vite preview` listens on localhost (IPv6).
- Write files with LF line endings.
