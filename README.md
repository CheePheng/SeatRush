# Seat Rush

[![CI](https://github.com/CheePheng/SeatRush/actions/workflows/ci.yml/badge.svg)](https://github.com/CheePheng/SeatRush/actions/workflows/ci.yml)

A ticket rush built to be played as a small game: one visitor and a queue of bots go after the
same seats at once, and the booking engine must never sell a seat twice, however the requests
race. Work in progress: the engine is built and tested; the game comes next.

## What runs where

- **The game** (next to be built) will run in the visitor's browser and be hosted as plain files.
  It is a portfolio demo: no live server takes part in it.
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
  (2026-12-10), and their tests still run in CI.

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

CI ([`ci.yml`](.github/workflows/ci.yml)) runs all of these on every push to `main` and every pull
request, the engine's tests on Docker.

## Licence

[MIT](LICENSE)
