# CLAUDE.md

Seat Rush is a one-minute concert-ticket rush played on a phone: a static portfolio demo whose game
runs in the browser, with a Java booking engine (Java 25, Spring Boot) that is proven in CI, not run
live. It is an independent, open-source showcase project. Public-facing docs and pages describe it
as that, and nothing else.

Start here: `.tools/HANDOVER.md` (local, gitignored; its "Now" section says where to pick up), then
`TASKS.md` (status, the decisions in force, what is next). Keep both up to date as you work.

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

## Decisions by the owner

- Seat Rush costs nothing past the $5 Workers Paid plan: no other spend is approved (2026-12-09).
- The demo is static (2026-12-10): the game runs in the visitor's browser and is hosted as plain
  files; the engine runs only in CI (its tests, and the native image playing a whole show), and the
  page says so. No container, no Workers AI, and so no spending limits, API token or secrets. The
  Worker, Durable Object and deploy workflow built to run the engine live are shelved.
- The game must be friendly to a first-time, non-technical visitor: one obvious action per screen,
  portrait phone first, plain words, technical detail behind a "How it works" panel, reduced motion
  respected, no sign-up, and it must work inside an iframe on the owner's portfolio
  (https://portfolio.doctorwilddoctorwild.workers.dev), so its CSP `frame-ancestors` must allow it.

## Environment (Windows dev machine)

- No Docker, no WSL, no system JDK or Maven: a portable JDK lives in `.tools/` (gitignored), with
  the Maven Wrapper; whatever needs Docker (container images, Testcontainers) runs in CI. Node 26
  and npm are installed; wrangler is used through npm. Write files with LF line endings.
- When a script must wait for a local server, check readiness with Node (`fetch`, setting
  `process.exitCode`, never calling `process.exit()` inside the promise); `curl` cannot reach
  localhost from background shells here, and `vite preview` listens on localhost (IPv6).
