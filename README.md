# Seat Rush

[![CI](https://github.com/CheePheng/SeatRush/actions/workflows/ci.yml/badge.svg)](https://github.com/CheePheng/SeatRush/actions/workflows/ci.yml)

A ticket rush built to be played as a small game: one visitor and a queue of bots go after the
same seats at once, and the booking engine must never sell a seat twice, however the requests
race. Work in progress: the engine and its Cloudflare host are built and tested; the game's
screens and the deployment come later.

## How it fits together

- **A Cloudflare Worker** refuses bad and excessive requests itself and passes the rest of the API
  to one **Durable Object**, which wakes the engine's container when someone plays, keeps each
  visitor's limits, and stops the container once no show has run for a few minutes.
- **The engine** (`engine/`) is Java 25 and Spring Boot 4.2 on PostgreSQL 18; once deployed, both
  run in one container. The queue lives in memory; seats, holds, payments and tickets live in
  PostgreSQL, where conditional updates and unique constraints enforce the guarantees. Every path
  that can finish a payment goes through one function, `settle()`, which locks the payment first.
- **Pretend Bank** is a fake bank inside the engine, on its own port and schema, called over HTTP
  with a real timeout.
- **Bots** are virtual threads that call the same booking code as the visitor.
- **The browser** will show the game and decide nothing.

[ARCHITECTURE.md](ARCHITECTURE.md) says what is built, where it runs and why.
[TASKS.md](TASKS.md) records what is done, how each part was checked, and what comes next.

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
