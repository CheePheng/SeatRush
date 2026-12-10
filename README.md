# Seat Rush

[![CI](https://github.com/CheePheng/SeatRush/actions/workflows/ci.yml/badge.svg)](https://github.com/CheePheng/SeatRush/actions/workflows/ci.yml)

A ticket rush built to be played as a small game: one visitor and a queue of bots go after the
same seats at once, and the booking engine must never sell a seat twice, however the requests
race. Play it in the portfolio it was made for, on a phone or a computer:
https://portfolio.doctorwilddoctorwild.workers.dev/#/integrations/seat-rush

## What runs where

- **The game** (`game/`) runs in the visitor's browser and is hosted as plain files, by an
  assets-only Cloudflare Worker (`wrangler.jsonc`) that runs no code. It is a portfolio demo,
  played inside the portfolio's viewer (opened on its own address, it sends the visitor there),
  and no live server takes part in it. The show it plays (the queue, 3,000 bots,
  432 seats and Pretend Bank) is a small TypeScript model of the engine's rules, with the
  engine's own settings (`shared/show-settings.json`). Its "How it works" panel says so, and
  shows the numbers of the latest show the real engine played in CI, with the run's link.
- **The engine** (`engine/`) is Java 25 and Spring Boot 4.2 on PostgreSQL 18. It does not run
  live. On every push, CI builds it into a native container image, with PostgreSQL inside, and
  plays a whole show in it, checking that no seat is sold twice and no payment is charged twice.
  The queue lives in memory; seats, holds, payments and tickets live in PostgreSQL, where
  conditional updates and unique constraints enforce the guarantees. Every path that can finish a
  payment goes through one function, `settle()`, which locks the payment first.
- **Pretend Bank** is a fake bank inside the engine, on its own port and schema, called over HTTP
  with a real timeout.
- **Bots** are virtual threads that call the same booking code as a buyer.
- **A Cloudflare Worker and a Durable Object** (`worker/`) were built and tested to run the engine
  live on Cloudflare Containers. They have been shelved since the demo became static
  (2026-12-10), with their config in `wrangler.live.jsonc`, and their tests still run in CI.

[ARCHITECTURE.md](ARCHITECTURE.md) says what is built, where it runs and why.
[TASKS.md](TASKS.md) records what is done and what comes next; its git history keeps the full
record of how each part was checked.

## Build and test

The engine needs Java 25:

    ./mvnw -B verify

Its tests start an embedded PostgreSQL 18; add `-Dseatrush.test.db=testcontainers` to run them on
Docker instead. On Windows, `scripts/setup-jdk.ps1` downloads a portable JDK and
`. .\scripts\env.ps1` sets it up for the session.

The Worker and the scripts need Node.js:

    npm ci
    npm test
    npm run typecheck
    node --test "scripts/tests/*.test.mjs"

The game is its own package:

    cd game
    npm ci
    npm test          # the model of the engine's rules
    npm run dev       # http://localhost:5173
    npm run build     # static files in game/dist
    npm run check     # browser checks on the build, in the installed Edge or Chrome
    npm run playtest  # five timed players and frame times on a slowed CPU, on the build
    npm run check:live  # the deployed game: its headers, the forward to the portfolio, a game to the ticket, other sites' frames refused
    npm run check:portfolio  # the deployed game as visitors play it, to the ticket in the portfolio's viewer

`node scripts/ci-show.mjs` refreshes the CI show the game's panel quotes (`game/src/ci-show.json`)
from the latest green run on `main`. To deploy the game: `npm run build` in `game/`, then
`npx wrangler deploy` at the root, with `WRANGLER_SEND_METRICS=false`.

CI ([`ci.yml`](.github/workflows/ci.yml)) runs all of these on every push to `main` and every pull
request, apart from the game's browser checks, play-tests and live checks, and the engine's tests
on Docker.

## Licence

[MIT](LICENSE)
