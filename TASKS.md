# TASKS

Last updated: 2026-12-09 (the rest re-planned after M7: three steps, each one builder session with
no separate review, and nothing spent past the $5 plan; see "The rest, re-planned", before M8a.
M7 built and checked: the first push; `ci.yml`, green on `main` with the engine's 256 tests and 1
integration test on Testcontainers `postgres:18`, the same counts as locally; actions pinned to
commit SHAs; `REPO_URL`; the owner dropped `native.yml`. Details under "Verified in M7").

## Status

- 2026-12-03: project created with `CLAUDE.md` (rules and the owner's decisions) and this file.
- 2026-12-03: design done. `ARCHITECTURE.md` was written from three research reports (Cloudflare
  Containers, the Java stack, the game), with sources checked as of 3 Dec 2026. Section 14 lists
  what is still unknown and the milestone that settles it. No code yet.
- 2026-12-03: design reviewed and revised. The review found four must-fix gaps: payments finished
  by a slower path taking the refund branch, a hold sweeper without a show filter, a readiness
  probe aimed at loopback-only endpoints, and an idle stop that engineer-view polling defeats. All
  four are resolved in `ARCHITECTURE.md` (D36, D10, D37, D23), most of the other sixteen issues
  were adopted, and the few disagreements are recorded in its Review notes. The decision log now
  runs D1 to D38. No code yet.
- 2026-12-03: M1 built and checked on this machine: the portable JDK, the Maven Wrapper, the
  engine skeleton, the test database extension and the dev engine. Every "Done when" item passed
  except one, which could not run as written: another program on this machine listens on
  `127.0.0.1:8080`, so the dev engine's API port was moved to 18080 for the check (details under
  Verified). Rerun that check on 8080 when the port is free. Next: M2.
- 2026-12-03: M1 reviewed and fixed. An independent review re-ran every check (all matched) and
  found one false sentence (how many repositories Flyway's parent POM declares, now corrected) and
  six problems in the code and tests. Each was reproduced here first, then fixed, with a test that
  fails without the fix (details under "Review of M1"). Ctrl+C on the dev engine is now tested (by
  hand only: the second review found that no test covered it). All of M1's "Done when" checks
  were run again on the fixed code (Verified); the one on port 8080 still cannot run as written.
  Two privacy points wait for the owner before M7's first push (Open owner decisions). Next: M2.
- 2026-12-03: M1 reviewed a second time and fixed. The review re-ran every check (all matched),
  found no false claim here, and reported five problems (details under "Second review of M1").
  Three were reproduced and fixed, each with a test or check that fails without the fix: nothing
  tested that the dev engine stops PostgreSQL on Ctrl+C; a second test run in one JVM got the
  first run's closed Spring contexts; and the Maven Central settings applied only through
  `env.ps1` (now `.mvn/maven.config`, read by every Maven run). Port 8080 is still taken here, so
  that check still cannot run as written; the native test job's database is recorded for M7. All
  of M1's "Done when" checks were run again (Verified). Next: M2.
- 2026-12-03: M2 built and checked on this machine: migration V2 (`shows`, `buyers`, `seats`,
  `tickets`), the show clock (and a wall clock moved by hand, for tests), `SeatService` (hold, the
  next-best fallback, extend, release, sweep, and the sale step that `settle()` will call in M3), a
  per-show sweeper that catches its own exceptions, the race and taken-seat classification, the
  seat part of the end-of-show check, and the test-only broken booking path. Every "Done when" item
  passed (Verified in M2). Three findings changed the design, each with its reason in
  `ARCHITECTURE.md` (6.3, 6.5, Section 7): a hold frees the buyer's own expired hold in a
  transaction of its own (inside the hold's transaction it can deadlock, and a test reproduces
  that); a failed attempt is classified from the seat as it read it just before its update (the
  newest commit time, as designed, would count attempts as races that were not); and the tickets
  table's key is the seat, not the short code. Three deliberately broken copies of the code (one
  line each) all failed the tests; in two of them, a seat CHECK constraint added in V2 refused the
  broken writes first. Next: M3.
- 2026-12-03: M2 reviewed and fixed. An independent review re-ran every check (all matched) and
  found no false claim here, but failed M2 on one broken guarantee: a hold could deadlock with
  its show's sweep, so `hold()` threw (or the sweep failed) with SQLSTATE `40P01`, against a
  sentence M2 had added to `ARCHITECTURE.md` 6.3. It also found three minor problems: the
  sweeper's thread ended on an `Error`; the statement check let one `UNION` branch's filter cover
  another; and a model sequence that threw named no seed, so it could not be rerun. Each was
  reproduced here first, then fixed, with a new test that fails without the fix (details under
  "Review of M2"); the review's three `Review*` tests are kept. The sweep now skips locked
  seats, and 6.3 says what a hold can wait for and why no deadlock can form. All of M2's "Done
  when" checks were run again on the fixed code (Verified in M2). Next: M3.
- 2026-12-03 to 2026-12-04: M3 built and checked on this machine: migration V3 (`payments`,
  `payment_events`, `refunds`, `idempotency_records`, and the tickets' foreign key to their payment)
  and Pretend Bank's own schema (V4, in `db/bank`); Pretend Bank on a second connector bound to
  `127.0.0.1:8090` with its own pool of 3 (charges by key, the staged late answer, the outbox with
  two copies of each event, refunds, voids as tombstones, the payer query); the port filter; the
  bank client (connect 1 s, read 4 s, no call inside a transaction); `settle()`, `cancel()`, the pay
  request with idempotency keys, the callback route, the reconciler (a lease, then `@Retryable` bank
  calls) and the money check of 6.6. Every "Done when" item passed with the shipped timings
  (Verified in M3) except one, which could not run as written (this clause added after M3's
  review): `/bank/*` answering `404` on port 8080 was checked on 18080 (the dev engine) and on
  random API ports (`PortTests`), because another program holds `127.0.0.1:8080`; rerun it on 8080
  when the port is free. The seeded run of 1,000 payments printed `chargedTwice=0`,
  `chargesWithoutTicketOrRefund=0` and `ticketsWithoutOneCharge=0`. Four deliberately broken copies
  each failed the tests meant to catch them. Findings that changed the design are in
  `ARCHITECTURE.md` (5, 6.3, 6.4, 7, 9, 12): a release locks the seat before it looks for a payment
  (looked for inside its own update, a payment recorded while it waited was missed, and a broken
  copy showed it); Pretend Bank's migrations live in `db/bank`; idempotency records carry a claim
  token; the background jobs do not start on their own in tests. A first recorded run (23:52) was
  set aside: in it the reconciler met none of the "same moment" test's payments, and the fault run
  had no staged timeout; both tests were reworked first (details under "Found in M3"). Next: M4.
- 2026-12-04: M3 reviewed and fixed. An independent review re-ran every check (all matched), found
  no false number here, and passed M3 with two should-fix items and five minor ones (details under
  "Review of M3"). Each was checked here first; one, a note on native images, cannot run here.
  Fixed, each with a test that fails without the fix: a staged first call that failed without
  timing out answered `staged: true` (the reviewer's test); two answers for one payment could
  disagree on `recoveredFromTimeout` (it is now fixed when the payment is captured, so the
  callback-before-the-timeout request answers `false`); and a background loop started while a stop
  still waited for a run kept its old thread looping. The pay request's half of the release
  guarantee had no test; the committed code was right, and the new test fails on a copy without
  the pay request's lock. Recorded: the port 8080 clause above, the payment tests Section 12
  promises for M4, and reflection hints for M7. All of M3's "Done when" checks were run again on
  the fixed code (Verified in M3); the one on port 8080 itself still cannot run as written. Next:
  M4.
- 2026-12-04: M3 reviewed a second time and fixed. The review re-ran every check (all matched),
  found no false number here, and passed M3 with one should-fix problem and four minor ones
  (details under "Second review of M3"). Each was checked here first. Fixed, each with a test that
  fails on the code before the fix: a second idempotency key for a hold could answer, and store,
  `409 hold_expired` for a hold the first key had just bought (the reviewer's test; the pay request
  now looks for the hold's payment again before it says the hold ran out); `chargedTwice` counted a
  buyer charged once without a ticket (it now counts buyers with two or more net charges, and
  `ticketsWithoutOneCharge` checks that the charge is the ticket's own buyer's, so nothing the old
  count caught is lost); the `201` did not say whether a retry found an earlier try's charge or made
  one (`retryFoundCharge`, stored with the payment by migration V5), and a retry for a payment whose
  hold was gone charged, then refunded (it now settles an earlier try's charge or voids the key).
  Also fixed: `PortTests` counted `[::1]`'s refusal on the bank's port without first showing that
  `[::1]` works on the host (it does here, so no test could fail before that fix). Recorded, with a
  test that shows it: the buyer's row, which a request keeping a seat's lock can wait for, is now in
  `ARCHITECTURE.md` 6.3, with a rule for M4. All of M3's "Done when" checks were run again on the
  fixed code (Verified in M3); the one on port 8080 itself still cannot run as written. Next: M4.
- 2026-12-04: M4 built and checked on this machine: `shared/show-settings.json` (every number of a
  show, which the engine reads strictly from its jar, and from which the earlier milestones'
  constants now come); the queue and its gate (`dev.seatrush.engine.queue`), the bots
  (`dev.seatrush.engine.bots`) and the running show (`LiveShow`, `ShowService`, `ShowCheck`):
  the waiting room and its shuffle, the gate (12 a second, 40 choosing, free seats counted with
  run-out holds), places, first estimates and admissions in `buyers`, estimates with
  `estimateBasis` and the rate-0 case, skip (8 times until the visitor's turn) and the wait log's
  fast-forward flag, turns, bots on virtual threads with seeded plans and a seat snapshot about 1 s
  (of show time) old ("up to 1 s" until M4's third review found it untrue), the scheduler's
  parallelism set to 2 in the engine and the tests, the show's end and the full `result` of 6.6 in
  `show_results` (migration V6). From M3's reviews: the concurrency test's buyers pay through
  `PaymentService`, and the model test has a run with pay, retry, callback and reconcile steps.
  Every "Done when" item passed (Verified in M4). One finding changed the design (`ARCHITECTURE.md`
  6.6): a mutation run showed that the designed out-of-order statement cannot see a buyer passed
  over and never admitted (a gate that let the second buyer in before the head, again and again,
  passed a whole show with `outOfOrderAdmissions: 0`); the check now counts such buyers as well, and
  the same mutation then failed the show test. Two more mutation runs failed the tests meant to
  catch them. The record's test count includes 6 tests of four `Review*` classes that a third review
  of M3 left untracked in the working tree; M4 did not commit them ("Found in M4"). Next: M5.
- 2026-12-04: M4 reviewed and fixed. An independent review re-ran every check (all matched) and
  found no false number here, but failed M4 on one must-fix problem: a payment that a callback or
  the reconciler captured just before the visitor's hold ran out (or after, before the sweep) left a
  visitor who had a ticket choosing a seat again. It also found one should-fix problem (while the
  gate waited for seats, the conductor read the seat counts about once a millisecond of show time)
  and seven minor ones (details under "Review of M4"). Each was checked here first. Fixed, each with
  a test that fails on the code before the fix: the conductor follows the visitor's hold as the
  database has it, and sends them back to choosing only when nothing can buy the seat with the hold
  any more; a token the gate already has no longer brings the next look 1 ms later (a whole seeded
  show read the counts 819 times, against the review's 7,295); the visitor's first hold or payment
  waits for their admission's write; `shows.speed` is written when a fast-forward ends at a sell-out
  or with the show; `noEstimate` counts the buyers never admitted too; a show's end releases the
  held seats again once its payments are settled; and `ShippedSettingsTests` checks the engine's
  parallelism in JVMs of their own. Recorded: a note here that blamed the 2 carriers for run-to-run
  spread (corrected), and what M5's `leave` must keep for the out-of-order check. The reviewer's
  three tests are kept, one changed so that a fix can pass it. All of M4's "Done when" checks were
  run again on the fixed code (Verified in M4): 212 tests, 0 failures (6 of them in the four
  `Review*` classes of the third M3 review, untracked until M5's review committed them). Next: M5.
- 2026-12-04: M4 reviewed a second time and fixed. The review re-ran every check (all matched) and
  found no false number here, but failed M4 on one must-fix problem: a visitor whose payment a
  callback or the reconciler had captured could hold a second seat, and paying for it charged them
  again, then refunded the charge. It also found one should-fix problem (a visitor sent back to
  choosing after the sell-out was never done, so the show stayed open) and three minor ones: the
  gate could let in one buyer more than there were free seats, it let 13 in within a second after a
  wait, and a bot whose hold ran across the 3:00 stop stayed choosing (details under "Second review
  of M4"). Each was checked here first: the reviewer's four tests failed as reported, and the fifth,
  found by reading, failed in a new test. Fixed, each with a test that fails on the code before the
  fix: the seat service gives a buyer who has a ticket no hold (`already_holding`), looking for the
  ticket in the hold's own transaction after its update; the show applies the bots' stop to a buyer
  it passed over once their request ends, so such a visitor is done (`sold_out`) and such a bot
  leaves (`stopped`); the gate compares the free seats with the buyers choosing as counted before it
  read the seats, a release that is running counting as one; and the gate's tokens are a due time
  kept exactly, so no second holds more than 12 admissions. Also fixed, found while fixing: after
  the 3:00 stop, a sale of the last seat left a queued visitor waiting until the 30-minute ceiling.
  The reviewer's four tests are kept as written; M2's `aBuyerGetsOneTicket` and the third M3
  review's untracked `ReviewLayerTwoRefundTests` now plant their second hold past the seat service.
  All of M4's "Done when" checks were run again on the fixed code (Verified in M4): 221 tests, 0
  failures (the same 6 untracked tests among them). Next: M5.
- 2026-12-04: M5 built and checked on this machine: API v1 over HTTP (`dev.seatrush.engine.api`):
  every engine route of `ARCHITECTURE.md` Section 5 with its payloads and problem details, an
  idempotency key on every `POST` under `/shows`, HMAC buyer tokens with nothing stored, `/state`
  with one cursor for the seat changes and the admissions and `nextPollMs`, `X-Visitor` and
  `X-Engine-Api` (`503 engine_restarting` for another version or none); the show limits (2 at once,
  one per visitor with `replaced`, quiet after 60 s or after the pause of a hidden page, `away`
  with the turn and the hold paused, `leave`); the engine report on 8081 (`/actuator/engine`), the
  management port closed to everything else, `/error` included; the load-test crowd routes under
  the `loadtest` profile only; quiet logging with the first request's address once per start;
  `shared/state.example.json` (a real answer), `scripts/play.mjs` and `scripts/check-log.mjs`.
  Every "Done when" item was run (Verified in M5); one could not run as written: `play.mjs` played
  against the dev engine on 18080, since another program still holds `127.0.0.1:8080`. Found on the
  way and fixed ("Found in M5"): `spring-boot:test-run` had stopped working in M4's review (a second
  test class with a `main`); a state could show the turn without its admission; a show ended before
  its doors reported `durationShowMs: -3000`; a crowd join waited out the conductor's look on a clock
  moved by hand. The last three are covered by tests; the first is not, and its fix broke the jar
  ("Review of M5", item 1). A test of the third M3 review, still untracked, failed in both of M5's
  first two full runs on a timing bound that Spring's back-off does not keep; the docs' jitter
  sentence was wrong too, and is corrected ("Found in M5"). (This entry said "each now covered" and
  "failed once" until M5's review, item 4.) Next: M6.
- 2026-12-04: M5 reviewed and fixed. An independent review re-ran every check (all matched) and
  found no false number here, but failed M5 on two must-fix problems: the engine jar did not start
  (its `Start-Class` named the dev app, which is only in `src/test`: M5's own fix for
  `spring-boot:test-run` did that), and once a show had ended, a used idempotency key was not
  honoured (a stored answer was not replayed, and "Try again" got `410` instead of its ticket). It
  also found five minor ones: the 2 KB test passed for the wrong reason, two sentences of the entry
  above were wrong, the quiet test could fail by timing, a hold extension could race with `away`,
  and the log checker missed compressed IPv6 addresses (details under "Review of M5"). Each was
  reproduced here first (the quiet test's timing with a scratch test under `.tools/`, not kept),
  then fixed; each fix of the engine or a script came with a test that fails on the code before it:
  `PackagedJarIT` starts the jar in `verify`; the key decides before the show's step, and a pay
  request to a show that is over takes no new payment and makes no new charge; the visitor's hold
  extension takes the lock of the pause's shifts; the checker uses Node's own IPv6 parser and has
  tests of its own. The two wrong sentences were corrected, with no test, and the quiet test's fix
  changed the test itself. (Until M5's second review, item 3, this entry said that each was fixed
  "with a test that fails on the code before the fix".) Also closed: the third review of M3, never
  recorded until now, whose four tests M4 and M5 ran and counted but never committed. Each was shown
  to fail on a copy of the code without what it guards, and all four are committed ("Third review of
  M3"); the counts above that included them now say so. All of M5's "Done when" checks were run
  again on the fixed code (Verified in M5): 240 tests and 1 integration test, 0 failures; `play.mjs`
  again on 18080, since another program still holds `127.0.0.1:8080`. Next: M6.
- 2026-12-04: M5 reviewed a second time and fixed. The review re-ran every check on a clean build
  (all passed again) and found the first review's seven findings fixed, but failed M5 on one
  must-fix problem: `away` pushed the visitor's hold with no busy mark, so the conductor could find
  the hold's time up from its old end and send the visitor back to choosing while the database kept
  the seat held for them for 3 more minutes (D19). It also found three minor ones: three codes were
  checked without their `type` and media type, though M5's record said otherwise; the entry above
  overstated its tests; and `play.mjs` could exit 0 with no ticket (details under "Second review of
  M5"). Each was reproduced here first. The must-fix is fixed at its root: every statement that
  moves the visitor's hold's end runs with the visitor marked busy until its end is in memory, and a
  pay request's `hold_expired` sends the visitor back to choosing only when nothing else of theirs
  is running. Checking the other paths that push or end a hold found the same end state three more
  ways (the push of a hold made while away, and a pay request racing the away's push or the
  visitor's extension); `HoldShiftRaceTests` shows each and fails on the code before the fix, as
  does the review's test, kept as written. The three codes are now checked in full, the entry above
  is corrected, and `play.mjs` fails a run with no ticket (`scripts/tests/play.test.mjs`, which
  fails on the script before the fix). All of M5's "Done when" checks were run again on the fixed
  code (Verified in M5): 245 tests and 1 integration test, 0 failures; `play.mjs` again on 18080,
  since another program still holds `127.0.0.1:8080`. Next: M6.
- 2026-12-04: M5 reviewed a third time: passed. The review re-ran every check on a clean build (all
  passed again: 245 tests and 1 integration test, 0 failures), found the findings of both earlier
  reviews fixed, and found no stuck visitor, lost wake-up or deadlock in the second review's fix. It
  reported one should-fix and one minor (details under "Third review of M5"): no test covered the
  second half of the pay request's new condition (the hold's end in memory has passed), and a poll
  handled after `away` ends the pause. The review's test for the first was run here on the code and
  on a copy without that half (it passes, then fails) and is committed; no engine code changed. The
  second is a protocol choice, now part of M10. Next: M6.
- 2026-12-04: M6 built and checked on this machine: the Worker and the Durable Object, run locally
  (`worker/`, TypeScript, wrangler 4.171.0 through npm). The Worker: Section 5's routing table; the
  method, path, `Origin`, size and type refusals, answered before any Durable Object call; the header
  allowlist; the visitor hash (an HMAC of the day's salt over the address, IPv6 by its /64), with the
  salt fetched once per isolate; three Rate Limiting bindings. `EngineHost`: SQLite (wakes and their
  awake intervals, show-less wakes, the day's salt, each visitor's shows); the stub made in one
  function with the name and the location hint; the alarm in `try`/`finally`; the idle stop from the
  engine report; the budget; the uptime and deploy drains; `monitor()`; the stats copy; `/status`,
  `/wake` and `/engine/stats`; one container-port interface with two transports. Also the `_headers`
  template and its generator, `wrangler.jsonc` and `wrangler.dev.jsonc` (their keys checked against
  wrangler 4.171.0's schema; neither `wrangler dev` nor the dry runs warned about one),
  `limits.cpu_ms: 100` from a measurement, `scripts/headers.mjs`, and 93 Vitest tests. Every "Done
  when" item was run (Verified in M6). One could not run as written: the dev engine's API ran on
  18080, since another program still holds `127.0.0.1:8080`; through `wrangler dev` the Durable
  Object reached it there and the management port on 8081, and `scripts/play.mjs` played two whole
  shows through Worker, Durable Object and engine. `wrangler deploy --dry-run` needs Docker even in
  dry-run mode, as the item foresaw, so M9's deploy from CI first validates the `containers` block; a
  copy of the config without it passed. Found on the way and fixed, each with a test that fails
  without its fix ("Found in M6"): workerd evicted the idle Durable Object in `wrangler dev`, and the
  dev transport's belief that the engine ran, kept in memory, went with it, so the next alarm closed
  the wake as "found stopped"; the belief is now in the object's SQLite, and the second play run's
  idle stop came on time through the quiet minutes. That belief then outlived a stopped `wrangler
  dev` and left an open wake that the next session would have counted as awake time; it now lapses
  5 minutes after the wake was last seen, checked on that very state. Next: M7.
- 2026-12-05: M6 reviewed and fixed. An independent review re-ran M6's checks and failed M6 on two
  must-fix problems: the alarm could stop the engine under a show that a `POST /shows` was still
  creating (the visitor got `201`, then `404 show_not_found`), and "Verified in M6" said its log
  check had searched for the visitor hash, when the value searched for was `play.mjs`'s own
  `X-Visitor`, which the Worker drops. It also reported a should-fix (a `201` read after the
  container's exit counted as a show running for good) and two minor problems (a visitor's show time
  ran to the next engine report, not to the show's end; a drain stopped the container with no time
  for the page's last poll). Each was reproduced here first, then fixed, with tests that fail on the
  code before the fix (details under "Review of M6"); the review's four tests are kept as written.
  (Added after M6's second review: the first must-fix was fixed only on the paths that review named.
  The alarm's own readiness probe was another way to the same `201`, then `404`, fixed in the next
  entry; and the drain's minute is now 3 minutes.)
  The engine report now also lists the shows that ended in the last 10 minutes (`endedShows`), and a
  drain stops a minute after the last show; `ARCHITECTURE.md` Sections 5, 9, 10 and 12 say so, with
  the reasons. All of M6's "Done when" checks were run again on the fixed code: 106 Vitest tests,
  and the engine's 247 tests and 1 integration test on a clean build, 0 failures; through `wrangler
  dev`, `play.mjs` played a whole show (the dev engine again on 18080), the object ended the
  visitor's show 3 ms after the engine logged its end, and the log check, now with the object's own
  hash, found none of the 8 values. Next: M7.
- 2026-12-05: M6 reviewed a second time and fixed. The review re-ran M6's checks (all matched) and
  found each fix of the first review working for the path it named, but failed M6 on one must-fix
  problem: while the alarm waited for its readiness probe, a Join's own probe could find the engine
  ready and get `201`, and the alarm then stopped the ready engine as not ready, so the visitor's
  next poll got `404`. That is the first review's must-fix by another path, which this file had
  called fixed (the entry above and "Review of M6" now say what that fix covered). The same cause,
  acting after an await on what was read before it, gave two should-fix problems (a report read
  after the container's exit re-opened the visitor shows the exit had ended; a stop decided after the
  exit left a stop with no wake, so every Join got `503 engine_restarting` while asleep) and a minor
  one (`POST /wake` answered ready for a stopping engine); the other minor one was the drain's
  minute, which left out D19's pause for a hidden page. Each was reproduced here first, with the
  review's six tests (kept as written). The fix is at the root: what the Durable Object does after an
  await it decides on the wake as it is after it, or not at all if the container exited. Looking at
  every other await found four more cases, each fixed with a test that fails without its fix: a drain
  begun after the exit, which refused every Join while asleep; `/engine/stats` answering from a gone
  engine's report; a Join whose wait for readiness crossed 2 h 50 min, or the visitor's 10th show of
  the hour, still forwarded; and two Joins of one visitor at once both passing the hourly limit at 9
  shows. A drain now stops 3 minutes after the last show, tied by a test to the engine's pause.
  `ARCHITECTURE.md` Sections 5, 9, 10 and 12 say so, with the reasons (details under "Second review
  of M6"). All of M6's "Done when" checks were run again: 121 Vitest tests passed (the engine did not
  change); through `wrangler dev`, `play.mjs` played a whole show (the dev engine again on 18080),
  the idle stop came 5 minutes after the show's end, and the log check with the object's own hash
  found none of the 8 values. Next: M7.
- 2026-12-05: M6 reviewed a third time: passed. The review re-ran every check on a clean build (all
  matched: the engine's 247 tests and 1 integration test, 121 Vitest tests, 0 failures; a whole show
  through `wrangler dev`, the dev engine again on 18080), found the findings of both earlier reviews
  fixed, and found no await in the Durable Object still deciding on what it read before it. It
  reported one should-fix and three minor problems (details under "Third review of M6"), left open
  because the build run's two fix rounds were used: failed refreshes of the stats copy count towards
  the alarm's three failed reports, so a short report outage with the engineer view open can stop the
  engine under running shows; the refresh is not single-flight; a show whose `201` was lost is not
  counted against the visitor's hour; five guards have no test that fails without them. The review's
  tests stay untracked until they are fixed (run here: 3 of 4 fail on 177143e). Next: M7; close these
  four, with the earlier reviews' minors, before its first public push. (Added when they were fixed:
  the next entry closes all four.)
- 2026-12-05: the four problems of M6's third review fixed. Each was reproduced on cc52850 first: of
  the review's four tests 3 failed with its values (the control passed), and with each of the five
  guards undone alone in a scratch copy all 121 committed tests still passed. Fixed in
  `worker/src/engine-host.ts`: the rule of three failed reports in a row counts the alarm's own
  reads, so a failed refresh of the stats copy counts and logs nothing (a good report, whoever read
  it, still starts the count again); the refresh is one read at a time, which requests that come
  meanwhile wait for, and none begins within 5 s of one that failed; a Join whose answer was lost
  goes on counting against the visitor's hour and day until a report asked after the loss, a `201`
  for its key (a replay is now counted, once per show) or its container's exit; and each of the five
  guards stays, with a test that fails with it alone undone (`/status`'s skip of the probe during a
  stop is not harmless: without it the page's `/status` waits for a stopping engine's readiness
  answer). The review's four tests are committed as written, with 17 new ones; on cc52850's
  `worker/src` 14 of the 142 fail, and each of 18 guards of the fix undone alone fails at least the
  test written for it. `ARCHITECTURE.md` Sections 4, 5, 9, 10 and 12 say what changed and why
  (details under "Third review of M6"). All of M6's "Done when" checks were run again: 142 Vitest
  tests passed (the engine did not change); through `wrangler dev`, `play.mjs` played a whole show
  (the dev engine again on 18080), the idle stop came 5 minutes after the show's end, and the log
  check with the object's own hash found none of the 8 values. Next: M7.
- 2026-12-06: M6 reviewed a fourth time (on 16087e8, 2026-12-05): passed, with two should-fix and
  three minor problems, all fixed now. Each was reproduced on 16087e8 first. After a failed engine
  report the alarm now reads again a minute later, whatever the stats copy projects, so the rule of
  three failed reports rests on reads a minute apart, as Section 9 says (a stop that needs no report
  is recorded under its own rule); before, once a time the copy projected had passed, three failed
  reads took about 2 s and stopped the engine under a show just made. The engine's paying model test
  compares the sales of one reconciler run in seat order, since a run settles in no fixed order and
  nothing depends on it (the engine's code did not change). The stats refresh's three untested
  behaviours have tests. A limit's `Retry-After` is the earliest the refusal may end: a minute at
  most when Joins not counted yet tip the count (the day's refusal had the same flaw, found while
  fixing the hour's). (Added after M6's fifth review: neither this nor the minute apart above held
  in every case; see "Fifth review of M6", items 1 and 2, both fixed since.) `ARCHITECTURE.md`
  describes the second review's counted-twice corner. The review's three tests are committed with
  12 new ones; on 16087e8's `worker/src` 11 of the 156 Vitest tests fail, and each of 10 removals
  (the fix's parts, and the three behaviours) fails at least the test written for it.
  `ARCHITECTURE.md` Sections 5, 6.4, 9, 10 and 12 say what changed
  and why (details under "Fourth review of M6"). All of M6's "Done when" checks were run again: 156
  Vitest tests passed; the engine's clean verify passed (248 tests and 1 integration test); through
  `wrangler dev`, `play.mjs` played a whole show (the dev engine again on 18080), the idle stop came
  5 minutes after the show's end, and the log check with the object's own hash found none of the 8
  values. Next: M7.
- 2026-12-06: M6 reviewed a fifth time (on 763f98d): passed. The review re-ran every check on a
  clean build (all matched: the engine's 248 tests and 1 integration test, 156 Vitest tests, 0
  failures; a whole show through `wrangler dev`, the dev engine again on 18080) and found the fourth
  round's fixes and its change to the model test sound. It reported two should-fix and two minor
  problems, left open, since this session's two fix rounds were used (details under "Fifth review of
  M6"): the alarm's three failed reports can still come less than a minute apart when a planned stop
  is put off before its alarm runs; the day's refusal can say 00:00 UTC for a refusal that ends at
  the next report; two branches of the `Retry-After` rule have no test; and the docs describe the
  limits' inexact cases for the hour only. The first two make sentences of the entry above, and of
  the fourth review's fixes 1 and 4, untrue in a corner; those are marked. The review's tests stay
  untracked until they are fixed (run here: 2 of 2 fail on 763f98d). Next: M7; close these four,
  with the earlier reviews' minors, before its first public push. (Added when they were fixed: the
  next entry closes all four.)
- 2026-12-06: the four problems of M6's fifth review fixed. Each was reproduced on 6bd0d2e first
  (its `worker/src` is 763f98d's): the review's two tests failed with its values, and with each of
  the two untested branches removed alone all 156 committed tests passed. An alarm that runs less
  than a minute after a failed engine report now reads no report, whatever set it: it decides the
  stops that need no report alone, and the next read comes a minute after the failed one, so the
  rule of three failed reports rests on reads a minute apart, as Section 9 says, also when the stop
  an alarm was planned for is put off before it runs (a Join puts off the 10-minute rule; 00:00 UTC
  cancels the 3 h stop). The day's refusal says 00:00 UTC only once the show time that no report
  can take back uses up the 30 minutes: the shows that ended, and each open show up to the latest
  moment the object knows it ran (its `201`'s arrival, or the asking of a report that listed it
  running); else a minute at most, as when Joins not counted yet tip the count. Before, it counted
  a show the engine had ended as running until the next report. (The review's suggestion, a minute
  whenever a counted show is open, would tell a visitor whose known time already uses up the day a
  minute, again and again.) (Added after M6's sixth review: not in two corners, where time it
  counted as known could still be taken back: an ended show counted in full, though a report whose
  answer came back sooner moves its end earlier, and a lost Join's show first learned from the
  ended list was known to run until that answer's arrival, which counted once a stale report
  re-opened it; see "Sixth review of M6", fixed since.) The two branches have tests, and
  `ARCHITECTURE.md` Sections 5, 9, 10 and 12 describe the day's inexact cases as well as the hour's
  (details under "Fifth review of M6"). The review's two tests are committed as written, with 8 new
  ones; on 6bd0d2e's `worker/src` 8 of the 166 Vitest tests fail, and each of 10 removals (the
  fix's parts, and the two branches) fails at least the test written for it. All of M6's "Done
  when" checks were run again: 166 Vitest tests passed (the engine did not change); through
  `wrangler dev`, `play.mjs` played a whole show (the dev engine again on 18080), the idle stop came
  5 minutes after the show's end, and the log check with the object's own hash found none of the 8
  values. Next: M7.
- 2026-12-06: M4's third review recorded, and its three minor problems fixed (details under "Third
  review of M4"). The review (on a4ec44c, 4 Dec) passed M4 and found no false number here, but
  reported three minor problems that no session had recorded: sentences that said the conductor
  looks "at least every 50 ms" of show time and reads the bots' snapshot "at most 1 s" apart, where
  a look's own work can make looks further apart (its probe: up to 51 ms at speed 1 and 212 ms at
  speed 8, and a snapshot 1,046 ms old); no test of turns or of the bots' plans; and no test that
  failed without the gate's carry (with each next token moved on from its admission, 11.9 a second,
  every gate test passed). Each was checked on 308015a first: the review's probe, on three runs of
  the seeded show, gave looks up to 52 ms apart at speed 1 and 217 ms at speed 8, snapshot reads up
  to 1,063 ms apart, and seat counts, said to be read "at least every 250 ms", up to 263 ms apart
  in a fast-forward; on HEAD only the API tests touched turns (refusals before the doors open and
  during the turn, and the cap of 10 extensions); and the break passed HEAD's 12 gate tests.
  Corrected: those sentences in `ARCHITECTURE.md` (6.1, 6.2, 6.5, 6.6, Section 8 and Appendix A's
  copy), Javadoc and comments in seven files and this file's M4 entry; the code did not change.
  New: `TurnTests` (3 tests), `BotPlanTests` (4) and a test of the gate's exact rate in
  `ShowQueueTests`. Each of 10 deliberately broken copies fails at least the test written for it;
  the test of a payment from the queue, which hung on its break at first, now fails it in 10 s. All
  of M4's "Done when" checks passed again in a clean verify: 256 tests and 1 integration test, 0
  failures. Next: M7.
- 2026-12-09: M6 reviewed a sixth time (on c15e4b9, 2026-12-07), with M4's changes of 2026-12-06:
  passed both, with one should-fix and one minor problem, both fixed now (details under "Sixth
  review of M6"). Each was reproduced on c15e4b9 first; the review's four tests failed with its
  values. Two times on the store's path for ended shows came from an answer's arrival, where the
  day's refusal needs the asking: an ended show counted in full, though a later report whose answer
  came back sooner moves its end earlier, and a lost Join's show first learned from the ended list
  was known to run until that answer's arrival, which counted once a stale report re-opened it. So
  a visitor was told 00:00 UTC (`Retry-After` 57530 and 57535 in the review's tests), and the next
  report let them through. Now the object's known time comes from the asking of reports only: a
  show listed as ended ran until that asking less the time since its end, no end is written below
  the known time, and an end that no later report can move is final (a show no report lists any
  more, an ended show that a report asked after its end no longer lists, and every show at its
  container's exit). Looking for the same flaw found three more corners, each now with a test: an
  end that no later report should move, moved earlier by a stale report; in development, the next
  wake's report moving the end a stop gave a show; and, from the first fix, an ended show known to
  run until a little before its counted end (by the report's round trip), where a retry is now
  told a minute until that end is final, about 10 minutes after it while the engine runs, or at the
  container's exit. The minor: 6.1's look sentence and `LiveShow.TICK_MS`'s Javadoc now say that a
  crowd buyer waiting to be placed brings the look at once, and that an end asked for cuts the
  wait, with no further look (`endRequested`'s Javadoc and 6.1's "Ending early" said "at its next
  look"); Javadoc only. The review's four tests are committed as written, with 7 new ones; on
  c15e4b9's `worker/src` 10 of the 177 Vitest tests fail, and each of 9 removals of the fix's parts
  fails at least the test written for it. The untrue sentences are marked or corrected (this
  file's entry of 2026-12-06 above, the fifth review's fix 2, the third review of M4's fix 1, the
  store's Javadoc), and `ARCHITECTURE.md` Sections 5, 6.1, 9, 10 and 12 say what changed and why.
  All of M6's "Done when" checks were run again: 177 Vitest tests passed; the engine's clean verify
  passed (256 tests and 1 integration test, 0 failures); through `wrangler dev`, `play.mjs` played
  a whole show (the dev engine again on 18080), the idle stop came 5 minutes after the show's end,
  and the log check with the object's own hash found none of the 8 values. Next: M7.
- 2026-12-09: M6 reviewed a seventh time, the sixth review's fixes only (ac880d4): passed, with
  three minor problems, all in the text, left open (details under "Seventh review of M6"). Every
  "Done when" check of M6 matched again (177 Vitest tests; `play.mjs` through `wrangler dev`, 432
  of 432 sold; the idle stop 5 min 0.019 s after the show's end; the dry run without the
  `containers` block, 72.95 KiB; the log check, none of the 8 values), and the round's claims held:
  10 of the 177 tests fail on c15e4b9's `worker/src`, and each of the 9 removals fails its tests. A
  random search of 60,000 scenarios of the store found no broken rule on ac880d4 and fails at once
  on c15e4b9. The sentences the review shows untrue are marked. This ends the review rounds of M6.
  Next: M7, with the three minor problems closed before its first public push.
- 2026-12-09: before M7's first push, without agents: the seventh review's three minor problems
  closed (item 1 in the docs, the owner's choice; items 2 and 3 in a Javadoc, this file and a
  test comment; details under "Seventh review of M6"). The owner's decisions carried out (under
  "Owner decisions before M7's first push"): every commit's author and committer email set to
  GitHub's noreply address, names and dates kept; the `CLAUDE.md` line reworded in every commit;
  the 1,229 citations of a commit ID in the 27 commits' files and messages replaced by the new
  IDs. Each rewritten commit was checked against its original: same names, dates and parents, and
  no change but those; no old ID, email or wording is left in the history. The MIT licence and a
  short README added, and `origin` set to the empty public repo. At the owner's request, a second
  pass the same day reworded the examples of the rule "Keep personal context out of tracked
  files" in `CLAUDE.md` in all 28 commits, mapping the 1,366 citations of a commit ID again, and
  was checked the same way. The owner confirmed the first push.
- 2026-12-09: the first push, at 17:25: `main` at 74d68bf, 28 commits, to the public repository
  https://github.com/CheePheng/SeatRush (`origin`; `main` tracks `origin/main`). GitHub's own first
  commit there, a LICENSE-only "Initial commit" (e736bc8) made by the create-repo form, was
  replaced, with the owner's OK, by a force push with lease (`--force-with-lease=main:e736bc8`).
- 2026-12-09: M7 built and checked (no separate review was planned): `.github/workflows/ci.yml`,
  two jobs on `ubuntu-24.04`, the engine's `./mvnw -B verify -Dseatrush.test.db=testcontainers` on
  Temurin 25 and the Worker's type check and Vitest tests with the scripts' `node --test` tests,
  each action pinned to a commit SHA; `scripts/ci-report.mjs`, which turns the test reports into
  notices, since the public API gives no job log without credentials; `REPO_URL` in
  `shared/repo.ts`; a CI badge and one sentence in the README. CI's first run (439103f) failed on
  one test that needed a folder a fresh clone lacks; fixed in 3559840. CI is green on `main`:
  https://github.com/CheePheng/SeatRush/actions/runs/48277947635 (3559840), with the engine's 256
  tests and 1 integration test (`PackagedJarIT`) on Testcontainers `postgres:18` (PostgreSQL 18.7),
  177 Vitest tests and 39 `node --test` tests, the same counts as locally. Maven recorded each of
  the 798 files it downloaded there as from `central`. The owner dropped `native.yml` on 2026-12-09
  to keep the project simple; the native image is first checked when the container image is
  built, the step after M7, which is to be re-planned. Details under "Verified in M7".
- 2026-12-09: the rest re-planned with the owner, who asked for a simpler plan and for Seat Rush
  to cost nothing past the $5 Workers Paid plan (details under "The rest, re-planned", before
  M8a): M8a and M9 become Step 2, M10 and M11 Step 3 (with a short "How it works" panel instead
  of M12), M14 and M15 Step 4; M8b, M12 and M13 are dropped; each step is one builder session that
  runs its own checks, with no separate review. The daily awake budget becomes 45 minutes; the
  owner sets blocking spending limits on Workers and Durable Objects and a $1 budget alert before
  the first deploy; the location hint is `apac`. Seat Rush's own deploys and normal pushes to
  `main` no longer need asking (`CLAUDE.md`). CI was green again on c2cf7af, the commit that
  recorded M7: https://github.com/CheePheng/SeatRush/actions/runs/48304935805. Next: Step 2.

### Verified in M7

Runs of 2026-12-09 from 17:42 to 18:18 on this machine (Windows 11, Node v26.3.1, Temurin
25.0.5.1+2, Maven 3.10.2 through the wrapper) and on GitHub Actions (`ubuntu-24.04`, Docker
28.0.4). Times are local (+08:00); the API's, marked Z, are UTC.

- Actions pinned to commit SHAs. `git ls-remote --tags` on each action's repository (18:09:01 to
  18:09:03, as when they were chosen): `actions/checkout` v7.0.1 and v7 are both
  3d3c42e5aac5ba805825da76410c181273ba90b1, `actions/setup-java` v6.3.0 and v6 both
  d1374f8ac74474200d16ef8ecee22c7ae7a51880, `actions/setup-node` v7.2.0 and v7 both
  8fccf151e3ba8038c300f83b40c8fd1e94f9c5ce; no `^{}` line, so each tag is lightweight and the SHA
  is the commit. `.github/workflows/` holds `ci.yml` only; its four `uses:` lines name these SHAs.
- `REPO_URL`: the public API (09:47:46Z) gives the repository's `html_url` as
  https://github.com/CheePheng/SeatRush, public, default branch `main`; `shared/repo.ts` holds the
  same address. `scripts/tests/repo-url.test.mjs` checks its form (no `.git`, no trailing slash).
- `scripts/ci-report.mjs`: the 13 tests of `scripts/tests/ci-report.test.mjs` pass; broken copies
  of the script fail some (18:08:36 to 18:08:41): without its CDATA handling 3 of 13, without the
  Maven Central address check 1, without the database check 1, and ignoring the repository named
  in `_remote.repositories` 1.
- Local, before the first CI push (17:48:53 to 17:49:01): `npm run typecheck` exit 0; Vitest 177
  tests passed; `node --test "scripts/tests/*.test.mjs"` 37 passed; `ci-report.mjs` on the reports
  of ac880d4's clean verify: 256 tests and 1 integration test, `PackagedJarIT` ran.
- CI's first run, on 439103f (pushed 17:49:33 to 17:49:35):
  https://github.com/CheePheng/SeatRush/actions/runs/48274762859, failed. The Worker job passed
  (09:49:43Z to 09:50:12Z: 177 Vitest tests, 37 `node --test` tests). In the engine job (09:49:44Z
  to 09:56:07Z) Surefire ran 256 tests with 1 error, so Failsafe did not run:
  `ZonkyDatabaseTests.theServersLiveOutsideTheBuildDirectory`, `NoSuchFileException` for
  `/home/runner/work/SeatRush/SeatRush/.tools/embedded-pg`. AssertJ's `endsWith(Path)` first
  resolves the folder on disk, and a fresh clone has no `.tools/embedded-pg` until zonky first
  starts, which it never does in CI. Reproduced here at 17:59:38 with `-Dseatrush.test.pg.dir` set
  to a missing folder; with `endsWithRaw` the test passes (17:59:56 to 18:00:02) and creates no
  folder. Fixed in 3559840. The job's log, asked for once through the API (09:56:17Z): 403, "Must
  have admin rights to Repository.", so these facts come from the run's annotations.
- That run also showed no "Downloading from" lines, while Maven 3.10.2 with `-B` here, into an
  empty repository, printed 171 (17:57:53 to 17:58:00), also with `CI=true` and
  `GITHUB_ACTIONS=true` (17:58:10 to 17:58:16). 3559840 added the step "Maven before the build"
  and `ci-report.mjs --maven-repo`, which reads Maven's `_remote.repositories` records and fails
  unless every downloaded file came from `central` (on the repositories of those two runs, 18:18:15:
  171 files in 139 folders each, all from `central`). The cause, from the second run and
  `setup-java`'s README at v6.3.0
  (read through the API, 10:15:37Z): `setup-java` adds `-ntp` to `MAVEN_ARGS` unless its
  `show-download-progress` is `true`. Left so, with the records as the check (`ARCHITECTURE.md`
  Section 13).
- Local clean verify on the tree committed as 3559840, `.\mvnw.cmd -B clean verify` (18:02:16 to
  18:07:32, exit 0, Maven's total 05:15 min): 256 tests and 1 integration test, no failure, error
  or skip; `ci-report.mjs` on its reports: 72 Surefire report files, `seatrush.test.db=zonky`,
  `PackagedJarIT` ran 1 test, passed. On the same tree (18:08:47 to 18:08:54): `npm run
  typecheck` exit 0; `npm test -- --reporter=default` 14 files, 177 tests passed; `node --test
  "scripts/tests/*.test.mjs"` 39 of 39.
- CI's second run, on 3559840 (pushed 18:07:55 to 18:07:58):
  https://github.com/CheePheng/SeatRush/actions/runs/48277947635, success (created 10:08:00Z,
  updated 10:14:35Z; read at 10:14:47Z). The Worker job (10:08:04Z to 10:08:35Z): Vitest 177
  tests and `node --test` 39 tests, no failure. The engine job (10:08:03Z to 10:14:34Z; the verify
  step 10:08:20Z to 10:14:21Z), from its notices:
  - Surefire: 256 tests, 0 failures, 0 errors, 0 skipped, in 72 report files;
    `seatrush.test.db=testcontainers`; `SELECT version()` = "PostgreSQL 18.7 (Debian
    18.7-1.pgdg13+5) on x86_64-pc-linux-gnu, compiled by gcc (Debian 14.2.0-19) 14.2.0, 64-bit";
    Java 25.0.5.1+2-LTS (Eclipse Adoptium), Linux amd64;
  - Failsafe: 1 test, `PackagedJarIT`, passed, in 2 report files; `seatrush.test.db=testcontainers`;
    the packaged jar's health `{"groups":["liveness","readiness"],"status":"UP"}` and "Started
    EngineApplication in 2.967 seconds";
  - Testcontainers started `testcontainers/ryuk:0.14.0` once and `postgres:18` once under
    `surefire:test (default-test)`, and the same under `failsafe:integration-test (default)`;
    `postgres:18` was `postgres@sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328`;
  - Maven: before the build `MAVEN_ARGS=[-ntp]`, and `~/.m2` held only `settings.xml` and
    `toolchains.xml`, no repository; after it, 798 files in 532 folders, each recorded as downloaded
    from `central`; no "Downloading from" lines.
- The "Done when" items: CI is green on `main` (the second run, above); the engine's tests ran on
  Testcontainers `postgres:18`, 256 and 1 in CI as in the local clean verify of 18:02:16; the
  `native.yml` item was dropped with it; `git ls-files` (18:17:16) lists 261 paths, none under
  `.tools/` or `.private/` and none named `.env*` or `.dev.vars`. Also: `mvnw` is tracked as
  100755; no build file sets `rerunFailingTestsCount`, and `ci.yml` passes none.

### Verified in M6

Runs of 2026-12-04 from 15:37 to 21:11 on this machine (Windows 11, Node v26.3.1, npm 11.16,
wrangler 4.171.0 with workerd 1.20261201.1, Vitest 5.1.2, TypeScript 7.0.2). The recorded test run
(21:04:51) is on the code committed with M6, whose only later changes are a comment in
`wrangler.jsonc` and the made-up country and city in two tests; `npm test` and `npm run typecheck`
on the committed files at 21:10:59: 8 files, 93 tests passed, 3.14 s; exit 0. Of the `wrangler dev`
runs, those from 20:38 to 20:41 (the reach check, the first play run, the headers and the dry runs)
came before both fixes of "Found in M6", the second play run and its idle stop after the first fix,
and the check of 21:03 after both.

- `npx wrangler dev --help` (15:37): no option mentions containers or Docker. wrangler's own code
  has a hidden `--enable-containers` flag ("Whether to build and enable containers during
  development") and the config key `dev.enable_containers` (default true; its Docker error says to set
  it to false or pass `--enable-containers=false`). `wrangler.dev.jsonc` has no `containers` block,
  so it needs neither. Every wrangler command ran with `WRANGLER_SEND_METRICS=false`; `npx wrangler
  telemetry status` with it (20:47): "Status: Disabled (set by WRANGLER_SEND_METRICS)".
- `npm test -- --reporter=default` from PowerShell, started 21:04:51: 8 test files, 93 tests passed,
  Vitest's duration 3.07 s (3.67 s wall with npm); then `npm run typecheck` (`tsc -p
  worker/tsconfig.json`): exit 0. (Here Vitest picks its "agent" reporter, which hides the console
  output of passed tests; `--reporter=default` keeps the CPU lines below.) The same command before
  the second fix, 20:47:54: 92 tests, all passed. The "Done when" items, by test:
  - the constant name and the location hint, made in one function: `engine-stub.test.ts` (4 tests:
    `idFromName("engine")` with `{ locationHint: "apac" }`; the function takes the environment only;
    no other source file names a Durable Object or calls the namespace; requests with any path,
    headers or address reach the same object);
  - production `frame-ancestors` is exactly `'self' https://portfolio.doctorwilddoctorwild.workers.dev`:
    `headers.test.ts` (5 tests; also, only the dev build adds `http://localhost:5174`, and the
    generator refuses a template whose `frame-ancestors` it would not fill itself);
  - each idle-stop decision from fake engine reports: `host-rules.test.ts` (each decision 1 ms
    before its threshold and at it) and, through the alarm, `engine-host.test.ts`: stopped 5 min
    after the last show ended, 2 min after a wake with no show, 10 min after the last show request
    though the report says a show runs, and after 3 failed reports in a row (a good report starts
    the count again);
  - the engineer view: `/engine/stats` and `/status` every 5 s for 10 simulated minutes after the
    visitor left; the engine stopped exactly 5 min after the leave, did not wake again, and no
    request reached the engine's API;
  - the alarm: a handler that throws (the stop signal fails) leaves the next alarm set 2 s later,
    and the stop completes with `destroy()` 10 s after the signal; with the storage failing, the
    alarm throws and the next one is still set; a request re-arms a lost alarm while the engine
    runs, and sets none while it sleeps;
  - the budget from stored intervals with no alarm running: 2 h 40 min stored, then a wake; at 2 h
    50 min less 1 ms the box office is open; at 2 h 50 min `POST /shows` and `POST /wake` get `503
    closed_for_today` (`Retry-After` the seconds to 00:00 UTC, `reopensAt` 00:00 UTC) while the
    running show goes on; at 3 h a show request stops the engine (`budget`) and gets
    `closed_for_today`; `usedTodayMs` is then 3 h exactly;
  - the rollover at 00:00 UTC: closed at 23:59:59 (`Retry-After: 1`), open at 00:00 with
    `usedTodayMs` 0, and a wake across midnight counts today's part only (5 min at 00:05); the pure
    rules, an interval across midnight included, in `host-rules.test.ts`;
  - the uptime drain: at 45 min a new show gets `503 engine_restarting` (`Retry-After: 10`) and an
    early wake `200 { engine: "restarting", prewake: false }`, the running show goes on, and the
    engine stops (`drained`) at the first alarm after it ends, or 30 min after the drain began with
    a show still running; also a drain on a new image (the next wake starts it) and on another API
    version (since M6's review, item 5, a drain stops a minute after the last show ended, not at
    the first alarm after; since its second review, 3 minutes after);
  - the visitor limits: the 11th show in an hour gets `429 visitor_hourly_limit` with `Retry-After`
    3030 (the first of the 10 plus an hour), a replayed `201` is not counted, another visitor is not
    refused, and an hour after the first show the visitor may start again; 30 min of show time today
    (two shows) gets `429 visitor_daily_limit` with `reopensAt` 00:00 UTC, and after 00:00 the
    visitor may start again;
  - the show-less wake cap: after 20 wakes with no show, `POST /wake` answers `200 { engine:
    "asleep", prewake: false }` and starts nothing, `POST /shows` still wakes the engine, and the
    next day an early wake works again;
  - IPv6 /64 keys: `visitor.test.ts` (9 tests: one key for a /64 however it is written, another when
    only the fourth group differs, IPv4-mapped addresses as IPv4) and `worker.test.ts` (one hash for
    two addresses of a /64);
  - the forwarded request: `worker.test.ts` sends `CF-Connecting-IP`, `X-Forwarded-For`,
    `X-Real-IP`, `True-Client-IP`, `CF-IPCountry`, `CF-Ray`, a cookie, a `cf` object and the
    visitor's own `X-Visitor` and `X-Engine-Api`; the Durable Object gets `authorization`,
    `content-type`, `idempotency-key` and `x-visitor` (the salted hash) only, and no `cf`. Through
    the real object the engine gets those and `x-engine-api: 1`, and neither the address nor the
    hash, the token or the key is in any log line;
  - a foreign `Origin`: `403 forbidden_origin` with the namespace untouched (no `idFromName`, `get`,
    fetch or salt call); so too a missing `Origin`, the portfolio's origin and `null`, and the
    `404`, `405`, size and type refusals.
  The other two files: `engine-ports.test.ts` (6 tests: which transport; `start()` with the image
  named `engine`, `instance: "basic"` and `enableInternet: false`; API requests to port 8080 and
  management reads to 8081, each with a timeout; the HTTP transport against two local Node servers;
  its belief kept in the flag it is given) and `cpu.test.ts`.
- CPU per invocation (`cpu.test.ts`, in the run of 21:04:51; Node v26.3.1, win32 x64; the means of
  1,000 runs after 100 to warm up, the CPU of the whole test process; the fakes' work included):
  `GET /status` 0.360 ms CPU, 0.326 ms wall; `GET /status` with the salt fetched (a new isolate)
  0.360 and 0.304; `GET /engine/stats` from the copy 0.235 and 0.252, with a report read 0.375 and
  0.384; `GET .../state` to the engine 0.234 and 0.237; `POST .../holds` 0.358 and 0.338; a `POST`
  refused for its `Origin` 0.016 and 0.017; the alarm 0.219 and 0.242; the object's start 0.047 and
  0.048; `POST /shows` 0.516 and 0.376, the dearest. The slowest single run took 23.7 ms of wall
  time (an alarm); the first request of the process, which also compiles the code it runs, 23.6 ms.
  The run of 20:47:54 gave 21.4 ms for the first request, 15.3 ms for the slowest run, and 0.469 ms
  of CPU for the dearest, `POST .../holds`. `limits.cpu_ms` is 100 in both configs, more than four
  times any of these (`ARCHITECTURE.md` Section 13).
- The dev engine on 18080: after `. .\scripts\env.ps1`, `.\mvnw.cmd -B -o spring-boot:test-run
  "-Dspring-boot.run.arguments=--server.port=18080"` (from a `.cmd` file under `.tools/`, "Found in
  M6"), started 20:37:25: "Tomcat started on ports 18080 (http), 8090 (http)", "Tomcat started on port
  8081 (http)", "Started EngineApplication in 4.434 seconds"; readiness `UP` at 20:37:46.
- `wrangler dev`: `node scripts/make-headers.mjs --dev --out worker/dev-assets/_headers` (15:50),
  then `WRANGLER_SEND_METRICS=false npx wrangler dev -c wrangler.dev.jsonc --var
  ENGINE_URL:http://localhost:18080` (20:38:10): "Ready on http://127.0.0.1:8787", with the bindings
  `ENGINE (EngineHost)` (Durable Object), the three rate limits, `ASSETS`, `ENGINE_URL` and
  `ENGINE_MGMT_URL`.
- Reaching the engine through `wrangler dev` (20:38, a Node script under `.tools/`): `GET
  /api/v1/status` `200` with `engine: "asleep"`; `POST /api/v1/wake` `200 {"engine":"ready",
  "prewake":true}` (readiness on 8081); `GET /api/v1/engine/stats` `200` with the engine report's
  stats (8081); a foreign `Origin` `403 forbidden_origin`; `GET /api/v1/test/crowds` `404`.
- `node scripts/play.mjs http://localhost:8787 --report http://localhost:8081 --secrets <file>`,
  20:38:44 to 20:39:24: exit 0; `POST /shows -> 201 in 107 ms`; the first payment staged (`202`), the
  retry `201` with the ticket, `chargeCount 1`, `recoveredFromTimeout true`, `settledBy "retry"`;
  result `sold_out`, 432 of 432 sold, `secondTicketsRefused 0`, `chargedTwice 0`, `checkComplete
  true`, `durationWallMs` 34425; all 10 checks "ok". Again after the first fix, 20:43:20 to
  20:44:12: exit 0, the same 10 checks "ok", 432 sold, `durationWallMs` 46179.
- The Durable Object's own lines in `wrangler dev`'s output: before the first fix, "waking the
  engine (early wake)", "the engine is ready, 23 ms after the start call", "a show ended (0
  running)", then "the engine has stopped (found stopped), awake 120 s" ("Found in M6"). After it:
  "waking the engine (for a show)", "the engine is ready, 18 ms after the start call", "a show ended
  (0 running)", "stopping the engine: no show for 5 minutes" and "the engine has stopped (exited,
  stopped: no show for 5 minutes), awake 349 s", with no request after the three that the reach
  script sent right after the play (20:44:12). The wakes as the object stored them
  (`.wrangler/state`, read with `node:sqlite`, read-only, 21:00): the first from 20:38:37.860, last
  seen 20:39:59.761 (the headers check), ended 20:40:37.912, "found stopped"; the second from
  20:43:20.551 to 20:49:09.888, `idle`, "exited", 5 min 0.016 s after the show ended (the engine's
  report at 20:49:15.253 said idle for 305,381 ms); a third, an early wake at 20:49:15.195 from a
  repeat of the reach script, still open when `wrangler dev` was stopped.
- `node scripts/check-log.mjs` on the saved `wrangler dev` output (165 lines) with each play run's
  secrets (21:05): none of the 8 values searched for (the token, its mac, 5 keys, and the secrets
  file's "visitor"). That "visitor" was `play.mjs`'s own `X-Visitor`, which the Worker drops, not
  the hash the system used, though `check-log` calls it the visitor hash; until M6's review (item
  2) this entry said "the visitor hash" too. The object's own hash was searched for first by the
  review (0 found in both logs of its run), then in the re-run of 2026-12-05 ("Review of M6"). It
  reports `wrangler dev`'s own lines: 109 lines per request (`[wrangler:info] GET
  /api/v1/shows/.../state 200 OK (9ms)`, a feature of local development; production has invocation
  logs off, D38) and 13 lines of its banner with `127.0.0.1:8787`. On the dev engine's log (151
  lines): none of the values; only the designed once-per-start line and the embedded PostgreSQL's
  two loopback listen lines, as in M5.
- `node scripts/headers.mjs http://localhost:8787/` (20:39:59): `200` with `content-security-policy:
  default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self';
  connect-src 'self'; frame-ancestors 'self' https://portfolio.doctorwilddoctorwild.workers.dev
  http://localhost:5174; base-uri 'none'; form-action 'none'; object-src 'none'` (the dev build),
  `referrer-policy: strict-origin-when-cross-origin`, `x-content-type-options: nosniff` and
  `permissions-policy: camera=(), microphone=(), geolocation=(), payment=()`; exit 0. On
  `/api/v1/status` it found `cache-control: no-store`, `x-content-type-options: nosniff` and
  `cross-origin-resource-policy: same-origin`, and no CSP ("headers: no Content-Security-Policy",
  exit 1, as written).
- `WRANGLER_SEND_METRICS=false npx wrangler deploy --dry-run` on `wrangler.jsonc`: 20:40:13, exit 1,
  "The directory specified by the "assets.directory" field in your configuration file does not
  exist" (`game/dist`). With a temporary stand-in `game/dist` (the dev page and the production
  `_headers`), 20:40:25, exit 1: "The Docker CLI is needed to build the configured image before
  deploying (even in dry-run mode) but could not be launched." A temporary copy of the config
  without its `containers` block, 20:40:38, exit 0: "Total Upload: 52.76 KiB / gzip: 14.41 KiB", the
  bindings listed, "--dry-run: exiting now." The stand-in and the copy were then deleted.
- After the second fix, `WRANGLER_SEND_METRICS=false npx wrangler dev -c wrangler.dev.jsonc --var
  ENGINE_URL:http://localhost:18080` again, with no engine running, on the state the first session
  left (21:03:07 to 21:03:37): before any request the object logged "the engine has stopped (found
  stopped), awake 300 s"; `GET /api/v1/status` answered `200` with `engine: "asleep"`, `boxOffice:
  "open"` and `usedTodayMs` 769396, the three wakes (120,052 + 349,337 + 300,007 ms). The stored
  third wake then ended at 20:54:15.202, its last sight plus 5 min. On the old rule the test of the
  same case counted 3 h and closed the box office (below).
- Stopped by the process ids started: at 20:49:46 to 20:50:01 the `wrangler dev` tree (workerd,
  esbuild, node, cmd) and the dev engine (cmd, the Maven and engine JVMs), then its PostgreSQL with
  `pg_ctl -m fast stop` ("server stopped"); at 21:03:37 the second `wrangler dev` (its wrangler
  process and two workerd; the rest had exited). No process of them left; 18080, 8081, 8090 and
  8787 free; 8080 still the other program's (PID 49328). Stopping workerd before wrangler, at
  20:49:46, made wrangler log "The Workers runtime crashed unexpectedly and is being restarted (crash
  #1)", its only warning; at 21:03 the wrangler process went first, and it logged nothing.

### Review of M6 (2026-12-05): each problem reproduced, then fixed

An independent review re-ran M6's checks and reported five problems: two must-fix, one should-fix
and two minor. Each was reproduced here first, on HEAD (6803030) or by a test written before the
fix, then fixed. The new tests were run on the unfixed code first (01:25:15, `npx vitest run`): 15
failed and 91 passed of 106, each failure the one its test guards (the review's 4, 6 in
`engine-host.test.ts`, 5 in `host-rules.test.ts`); one more new test, for an engine from before the
fix, passes on both, as it should. The review's `worker/test/ReviewShowCreationRace.test.ts` (4
tests) is kept as written. Then each guard of the fix was undone in a copy, one at a time (01:33:30,
a scratch script under `.tools/` that restores each file; the tree was unchanged after), and the
tests named below caught each. All times +08:00, on this machine; Vitest from PowerShell, Maven
after `. .\scripts\env.ps1`.

1. Must-fix: the alarm could stop the engine under a show that a `POST /shows` was creating, so
   the visitor got `201` and then `404 show_not_found`, against Section 9 ("no show is cut short by
   a drain") and D23. Reproduced on HEAD (01:14:06, `npx vitest run
   worker/test/ReviewShowCreationRace.test.ts`): 4 tests, 4 failed, tests 1 to 3 with `{ poll: 404,
   signals: [ 15 ] }` where `{ poll: 200, signals: [] }` was expected. Two gaps: the alarm read its
   report across an await, during which the input gate let a Join in, and the engine lists a show
   only once it has made it, so a report answered meanwhile said no show ran and the idle rule (or a
   drain's end) stopped the engine; and `createShow` checked for a stop or a drain before it waited
   for readiness and the forward, never after. Fixed in `worker/src/engine-host.ts` and
   `host-rules.ts`: after its awaits a Join checks for a stop, a drain and its wake once more, then
   counts itself as on its way (`creating`, with a count of starts and ends, `creationEvents`), with
   nothing in between that the alarm could run in. The alarm notes that count before it asks for the
   report; if a Join was on its way, or one started or ended while the report was read, `decideStop`
   takes nothing about idleness from it (`showMayBeStarting`: no idle, show-less or drain-end stop),
   and the alarm looks again a second later. The budget, the 10-minute rule, three failed reports and
   a drain's 30 minutes still stop. A report also no longer ends a visitor's show counted at or after
   the moment it was asked for (the review saw such a row end at once). Found on the way: a
   readiness answer that came after the wake's 90 s were up marked the stopped wake ready and counted
   it as a measured wake; the probe now leaves a stopping wake alone. Tests besides the review's: in
   `engine-host.test.ts`, "a Join the engine refuses while the alarm reads its report puts the idle
   stop off by a second only" (on HEAD it stopped, `[ 15 ]`), "a report asked for before a show was
   counted does not end that show" (on HEAD the row ended at once) and "refuses a show whose request
   waited for readiness while its wake was stopped, and does not count that wake" (on HEAD `201`, not
   `503`); in `host-rules.test.ts`, "takes nothing about idleness from a report that a show request
   overlapped" (on HEAD `idle`). The fakes' `holdPort` holds one request to a container port (the
   engine answers at once and the answer waits, or the request waits before the engine sees it), so
   each interleaving runs in a set order. Undone one at a time: without the second check, the refusal
   test failed; without putting the stop off, review tests 1 to 3 and the refused-Join test; without
   the count of starts and ends, review test 2 and the refused-Join test; without the count in
   flight, review tests 1 and 3; without the report's asking time, the report-before-count test;
   without the probe's guard, the refusal test. (Added after M6's second review: this fixed the paths
   named here only. The alarm's own readiness probe was another way to the same `201`, then `404`:
   while it waited, a Join's probe found the wake ready and the Join got `201`, and the alarm then
   stopped the wake as not ready. See "Second review of M6".)
2. Must-fix: "Verified in M6" said its log check had searched for "the visitor hash". Reproduced in
   this run: `play.mjs` sends its own random `X-Visitor` (32 hex digits, `247551a7...`), which the
   Worker's allowlist drops, and `--secrets` wrote that value; the hash the system used, read from the
   Durable Object's `visitor_shows`, is another (a 64-digit HMAC, `dde35d04...`). The entry is
   corrected, and `play.mjs --secrets` now says so in its help and its output. The check was run
   again with the object's hash (read read-only with `node:sqlite` from the dev object's SQLite under
   `wrangler dev --persist-to`, by a scratch script under `.tools/` that writes it into a copy of the
   secrets file), 01:46:13: on `wrangler dev`'s output (76 lines) and the dev engine's log (127
   lines), none of the 8 values; none either with `play.mjs`'s own; and a scratch copy of the engine
   log with the hash appended gave "FOUND the visitor hash", so the search does look for it. As in
   M6, `wrangler dev`'s output had its own lines per request (42) and banner lines with
   `127.0.0.1:8787` (13), and the engine's log the designed once-per-start line and the embedded
   PostgreSQL's two loopback listen lines.
3. Should-fix: a `201` read after its container had exited was counted as a show running for good,
   so the visitor's show time grew with the clock until another wake's first report. Reproduced:
   review test 4 (01:14:06), `429 visitor_daily_limit` 31 minutes later where `503 engine_waking` was
   expected. Fixed: such a `201` counts for the visitor's hour but ends with its container
   (`ended_ms` the wake's end, or the `201`'s arrival if later), so with no show time. Tests: review
   test 4 and "counts a show whose 201 arrives after its container exited as ended then, with no show
   time" (on HEAD the row stayed open). Undone, both failed.
4. Minor: a visitor's show time ran to the first report that no longer listed the show, up to the
   alarm's minute late (13.0 s in the review's dev run). Fixed in the engine and the object: the
   engine report lists `endedShows` (`{ showId, visitor, ranForMs, endedForMs }`, the shows that
   ended in the last 10 minutes; `ShowService`, `EngineReportEndpoint`), and the object ends each show
   at the report's arrival less `endedForMs`, adding one it never counted from those times; with an
   engine that sends no such list (an older image during a deploy) the old rule stays. Tests:
   `ShowLimitsTests` (the report lists the ended show with its visitor, `ranForMs` 1500 and
   `endedForMs` equal to `idleForMs`, 5,000 more 5 s later, still listed at 599,999 ms and gone at
   600,000), `ManagementPortTests` (the key), "counts a show's time up to when the engine says it
   ended, not up to the next report" (on HEAD it ended at the report), "ends a show at the report
   that no longer lists it when the engine does not say when it ended" (passes on both, as it should)
   and two `parseReport` tests. The two Java classes alone
   (`-Dtest=ShowLimitsTests,ManagementPortTests`, offline): 8 tests, 0 failures (finished 01:32:11,
   Maven's time 29.464 s); with HEAD's two main files put back, 2 failures, one in each class
   (finished 01:32:46), then the fixed files restored.
   Undone in the object, the exact-end test failed. In this run's dev check the engine logged the
   show's end at 01:45:04.476 and the object's row ended at 01:45:04.479, set by the alarm of
   01:45:30.176 from its report.
5. Minor: a drain stopped the container at the first alarm whose report showed no show running, with
   no time for the page's last poll (it polls once a second, and an ended show's result lives only as
   long as the container). Reproduced by a test written before the fix, "stops a drained engine a
   minute after the last show ended, so the page's next poll still gets the result": on HEAD the
   alarm a second after the show's end stopped the engine (`[ 15 ]`). Fixed: `HOST.drainGraceMs`, 60
   s; a drain stops once no show has run for a minute (the engine itself takes a page silent for 60 s
   as gone, D21), and `nextAlarmAt` schedules that moment. Tests: that one (the poll a second after
   the end gets `200` with the ended phase, and the stop comes 60 s after the end) and, in
   `host-rules.test.ts`, "stops a drain once no show has run for a minute, or 30 minutes after it
   began" (on HEAD `drained`) and a `nextAlarmAt` case (on HEAD the alarm a minute later instead of
   at 40 s). With the minute undone in `decideStop`, the drain test and that first `host-rules` test
   failed. (Changed in M6's second review to 3 minutes: the minute left out a page that said it was
   hidden, which polls again only when shown and which the engine waits for up to 3 minutes, D19 and
   D21. See "Second review of M6".)

All of M6's "Done when" checks again, on the fixed code:

- `npm test -- --reporter=default` from PowerShell, started 01:42:40: 9 test files, 106 tests
  passed, Vitest's duration 3.21 s; then `npm run typecheck`: exit 0. (Also 106 passed at 01:29:15
  and 01:35:33.) The CPU lines (Node v26.3.1, win32 x64): the dearest mean `POST .../holds`, 0.469
  ms CPU and 0.400 ms wall; `POST /shows` 0.422 and 0.415; the alarm 0.266 and 0.278; the slowest
  single run 27.3 ms of wall time (an alarm), and the first request of the process 27.1 ms.
  `limits.cpu_ms` 100 is more than 20 times the dearest mean, as the test requires ("Found in M6"
  on the single runs). The files as committed differ from that run's only in this file and a
  comment in `cpu.test.ts`; on them, started 01:54:41: 106 tests passed, 2.84 s, and `npm run
  typecheck` exit 0 (the dearest mean `POST .../holds`, 0.406 ms CPU; the slowest single run 27.4
  ms, an alarm; the first request 27.2 ms).
- `.\mvnw.cmd -B clean verify`, 01:36:19.955 to 01:42:16.743 (356.79 s): BUILD SUCCESS, 247 tests
  (Surefire) and 1 integration test (Failsafe, `PackagedJarIT`), 0 failures; Maven's time 05:55 min.
- `node --test "scripts/tests/*.test.mjs"` (01:41:36): 25 tests, 25 passed.
- `npx wrangler dev --help` (01:43:42): no option mentions containers or Docker.
- The dev engine on 18080, from a `.cmd` file under `.tools/` (01:43:46): "Tomcat started on ports
  18080 (http), 8090 (http)", "Tomcat started on port 8081 (http)", "Started EngineApplication in
  3.013 seconds"; readiness `UP` at 01:43:59. Port 8080 no longer answered from 01:43 (the other
  program's process, PID 49328, was not running), but the run kept 18080 as this session's rules
  say, since that program may take its port again.
- `node scripts/make-headers.mjs --dev --out worker/dev-assets/_headers`, then
  `WRANGLER_SEND_METRICS=false npx wrangler dev -c wrangler.dev.jsonc --var
  ENGINE_URL:http://localhost:18080 --persist-to <a new folder under .tools/>` (01:44:06): "Ready on
  http://127.0.0.1:8787", with the same bindings as in M6.
- The reach script (01:44:30): `GET /api/v1/status` `200` with `engine: "asleep"`; `POST
  /api/v1/wake` `200 {"engine":"ready","prewake":true}`; `GET /api/v1/engine/stats` `200` with the
  engine report's stats; a foreign `Origin` `403 forbidden_origin`; `GET /api/v1/test/crowds` `404`;
  `OPTIONS /api/v1/shows` `405` with `Allow: POST`.
- `node scripts/play.mjs http://localhost:8787 --report http://localhost:8081 --secrets <file>`,
  01:44:34.854 to 01:45:07.346: exit 0; `POST /shows -> 201 in 117 ms`; the first payment staged
  (`202`), the retry `201` with the ticket, `chargeCount 1`, `recoveredFromTimeout true`, `settledBy
  "retry"`; result `sold_out`, 432 of 432 sold, `secondTicketsRefused 0`, `chargedTwice 0`,
  `checkComplete true`, `durationWallMs` 26335; all 10 checks "ok".
- `node scripts/headers.mjs http://localhost:8787/` (01:45:12): `200` with the dev build's CSP, the
  same as M6's, exit 0. On `/api/v1/status`: `cache-control: no-store`, `x-content-type-options:
  nosniff` and `cross-origin-resource-policy: same-origin`, and no CSP (exit 1, as written).
- `WRANGLER_SEND_METRICS=false npx wrangler deploy --dry-run` (01:45:29 to 01:45:50): as it is, exit
  1, `game/dist` does not exist; with a temporary stand-in `game/dist` (the dev page and the
  production `_headers`), exit 1, "The Docker CLI is needed to build the configured image before
  deploying (even in dry-run mode)"; a temporary copy of the config without its `containers` block,
  exit 0: "Total Upload: 58.24 KiB / gzip: 15.95 KiB" (the review's run: 54.04 KiB), the bindings
  listed, "--dry-run: exiting now." The stand-in and the copy were then deleted.
- The object's own lines in `wrangler dev`'s output: "waking the engine (early wake)", "the engine
  is ready, 14 ms after the start call", "a show ended (0 running)", then "stopping the engine: no
  show for 5 minutes" and "the engine has stopped (exited, stopped: no show for 5 minutes), awake 334
  s", with no request after the headers check. Its SQLite, read read-only at 01:46 and again after
  the stop: one wake, an early wake from 01:44:30.155 (ready 14 ms later, `show_ran` 1) to
  01:50:04.501, `idle`, "exited", last seen by the alarm that stopped it at 01:50:04.496, 5 min
  0.017 s after the visitor's show ended by its row (5 min 0.020 s after the engine's log line);
  and the one visitor show, from 01:44:35.089 (the `201`'s arrival) to 01:45:04.479.
- Stopped by the process ids started (each recorded when it started): at 01:50:37.687 the wrangler
  process of `wrangler dev` first (it logged nothing more, and the rest of its tree, workerd,
  esbuild, node, `cmd` and the shells, had exited 1.5 s later); at 01:50:53 the dev engine's JVM,
  after which its Maven JVM and `cmd` exited (Maven: "Process terminated with exit code: -1"); then
  its PostgreSQL, `pg_ctl -D <its data folder> -m fast stop` at 01:50:58 ("server stopped"). At
  01:51:04 none of those ids was alive and no process named the run's folders; at 01:51:08 nothing
  answered on 8787, 18080, 8081, 8090 or 8080 (Node `fetch`). `check-log` on the complete logs (78
  and 147 lines, the engine's ending with Maven's lines about the stop): none of the 8 values. The
  two folders this run's `wrangler dev` made under `.wrangler/tmp` were removed.

### Second review of M6 (2026-12-05): each problem reproduced, then fixed

A second independent review re-ran M6's checks (all matched the entries above) and found each fix of
the first review working for the path it named, but reported five problems: one must-fix, two
should-fix and two minor. The first four have one cause. While the Durable Object waits for the
container (a readiness probe, the engine report, `inspect()`, a forwarded request), the input gate
lets the alarm, other requests and `monitor()` run, and the object then acted on the wake row, the
time or the limits it had read before the await. The review's six tests
(`worker/test/ReviewAlarmAfterAwait.test.ts`) are kept as written. All times +08:00, on this
machine; Vitest from PowerShell.

Reproduced on HEAD (d905e29) at 02:29:06, `npx vitest run worker/test/ReviewAlarmAfterAwait.test.ts`:
6 failed of 6, with the review's values.

1. Must-fix: the alarm's waking branch awaited its readiness probe, then decided on the wake row and
   the time it had read before it. A Join's probe that found the engine ready meanwhile gave the
   visitor `201`, and the alarm then stopped the ready engine as `wake_timeout`: test 1, `{ poll:
   404, signals: [ 15 ], stopReason: "wake_timeout" }`. It is the first review's must-fix 1 by
   another path, which the Status entry and "Review of M6" item 1 called fixed; both now say what
   that fix covered.
2. Should-fix: the engine report's reader wrote after its await with no check that its wake was still
   open. A report answered before an out-of-memory kill and read after it re-opened the visitor show
   that the exit had ended, so it ran for good: test 2, `openAfterReport` 1, and the same visitor 31
   minutes later `429 visitor_daily_limit`.
3. Should-fix: a stop decided after the container exited during the alarm's awaits (`wake_timeout`
   on the old row, or the 10-minute rule, which counted from the wake's start once the exit had
   cleared the wake's last show request) left a stop with no wake, so every Join got `503
   engine_restarting` while `/status` said asleep: tests 3 to 5, `{ status: "asleep", join: 503,
   code: "engine_restarting", starts: 1 }`; test 5 also stored `no_show_requests` as the crashed
   wake's stop reason.
4. Minor: `POST /wake` answered from its probe's answer: `200 { engine: "ready", prewake: true }` for
   a wake the alarm had stopped meanwhile (test 6).
5. Minor: Section 9 and the setting's comment justified the drain's minute by D21's quiet minute
   only. A page that said it was hidden polls again only when it is shown, and the engine waits for
   it up to its pause left, at most 3 minutes (D19), so during a drain such a page, back after more
   than a minute, lost its result (`404`). The review wrote no test for it; the tests below that
   expect 3 minutes fail on HEAD's code.

Fixed in `worker/src/engine-host.ts` at the root: what the object does after an await it decides on
the wake as it is after it (`openNow`: the container still runs and the wake is still the open one),
at the time it is then, or not at all. The alarm's waking branch decides on that row after the probe
(a wake that is ready by then is left to the next alarm, which reads a report), and its ready branch
after `inspect()` and the report; the report's reader writes nothing for a wake whose container
exited while it was read; `POST /wake` answers with the engine's state after its probe. Looking at
every other await after which the object acts found four more cases of the same cause, each fixed,
with a test in `engine-host.test.ts` ("what is done after an await is decided on the state after it")
that fails without its fix:

- a drain begun after the container exited, from a forwarded request's `engine_restarting` or from
  `inspect()`, outlived the wake and refused every Join while the engine slept; a drain is now begun
  only on a wake that is open;
- `/engine/stats` whose report was read after the exit answered with the gone engine's numbers; it
  now answers `503 engine_asleep`;
- a Join that waited for readiness was forwarded on the budget and the visitor's limits as read
  before the wait: one whose wait crossed 2 h 50 min got `201`, not `503 closed_for_today`, and one
  that waited while the same visitor's other Join made their 10th show of the hour made an 11th. Both
  are now checked again after the wait;
- two Joins of one visitor at once, with different idempotency keys, each passed the hourly limit at
  9 shows, so the visitor had 11 (D25 and Section 10 call the limits exact). A Join now counts as a
  show of the visitor's hour from when it is forwarded until its show is counted (in memory, by key,
  so a retry with its own key is not refused for it).

Problem 5: `HOST.drainGraceMs` is now 3 minutes, and a new test in `host-rules.test.ts` reads
`shared/show-settings.json` and fails if the grace is shorter than the engine's pause
(`timers.awayLimitMs`) or its quiet minute (`limits.quietAfterWallMs`), or not shorter than the idle
stop. `ARCHITECTURE.md` Sections 5, 9 (the alarm's item 5 and Draining), 10 and 12 say what changed
and why.

The tests, on HEAD's `worker/src` in a scratch copy (`.tools/m6r2-check.mjs`, 13:55:51; the tree was
not touched): 21 failed and 100 passed of 121, the review's 6, the 8 new tests, and the 7 drain tests
that now expect 3 minutes (4 in `engine-host.test.ts`, 3 in `host-rules.test.ts`). Then each guard of
the fix was undone alone in the fixed code (13:55:53 to 13:56:17), and the tests named caught each:
the waking branch on the old row and time (review tests 1 and 3) or on a closed wake (test 3); the
ready branch on a closed wake (tests 4 and 5); the report's reader without its check (test 2 and the
stats test); a drain without its check (the two drain tests); `/wake` answering from the probe (test
6 and the early-wake test); no budget check after the wait, and no limit check (one test each); Joins
on their way not counted (the two tests of Joins on their way), counted with the same key (the retry
test), or counted only until the answer, before its body was read and the show counted (the body
test); and the grace back at a minute (7 tests). The engine did not change in this round.

Accepted, not fixed: a report that the alarm reads while a Join is on its way may already list that
Join's show, and the object then adds it from the report while the Join still counts itself. For
that moment the visitor's hour counts the show twice, so another Join of theirs could be refused
(`429` with `Retry-After`) when they have 9 shows in the hour, not 10. The limit is then stricter by
one, never looser. (Since M6's fourth review a test asserts it, `ARCHITECTURE.md` Sections 9 and 10
describe it, and its `Retry-After` is a minute at most.)

All of M6's "Done when" checks again, on the fixed code:

- `npm test -- --reporter=default` from PowerShell, started 14:00:22.956: 10 test files, 121 tests
  passed, Vitest's duration 1.76 s; then `npm run typecheck`: exit 0. (Also 121 passed at 13:51 and
  13:55:15.) The CPU lines (Node v26.3.1, win32 x64): the dearest mean `POST /shows`, 0.282 ms CPU
  and 0.242 ms wall; the alarm 0.124 and 0.129; the slowest single run 12.0 ms of wall time (an
  alarm), and the first request of the process 19.6 ms. The files as committed differ from that
  run's only in this file; on them, started 14:10:03: 121 tests passed, 1.72 s, and `npm run
  typecheck` exit 0 (the dearest mean `POST /shows`, 0.297 ms CPU; the slowest single run 12.5 ms,
  an alarm; the first request 21.0 ms).
- The engine (`engine/`), `shared/` and `scripts/` are unchanged since d905e29 (`git diff --stat
  d905e29` on them prints nothing), so `.\mvnw.cmd -B clean verify` was not run again. Its last run
  on this machine was the second review's own, on d905e29 (its log under `.tools/`: 01:58:53 to
  02:04:42, BUILD SUCCESS, 247 tests and 1 integration test, 0 failures), and the dev engine below
  ran from that build.
- `node --test "scripts/tests/*.test.mjs"` (14:00:31): 25 tests, 25 passed.
- `npx wrangler dev --help` (14:00:39): no option mentions containers or Docker (the same text as in
  the first review's re-run).
- The dev engine on 18080, from a `.cmd` file under `.tools/` (started 14:00:51): "Tomcat started on
  ports 18080 (http), 8090 (http)", "Tomcat started on port 8081 (http)", "Started EngineApplication
  in 3.219 seconds"; readiness `UP` at 14:01:07.567. Port 8080 did not answer (14:00:48), but the run
  kept 18080.
- `node scripts/make-headers.mjs --dev --out worker/dev-assets/_headers` (14:01:22), then
  `WRANGLER_SEND_METRICS=false npx wrangler dev -c wrangler.dev.jsonc --var
  ENGINE_URL:http://localhost:18080 --persist-to <a new folder under .tools/>` (14:01:27): "Ready on
  http://127.0.0.1:8787", with the same bindings as in M6.
- The reach script (14:01:39): `GET /api/v1/status` `200` with `engine: "asleep"`; `POST
  /api/v1/wake` `200 {"engine":"ready","prewake":true}`; `GET /api/v1/engine/stats` `200` with the
  engine report's stats; a foreign `Origin` `403 forbidden_origin` on `/wake` and on `/shows`; `GET
  /api/v1/test/crowds` `404`; `OPTIONS /api/v1/shows` `405` with `Allow: POST`.
- `node scripts/play.mjs http://localhost:8787 --report http://localhost:8081 --secrets <file>`,
  14:01:44.367 to 14:02:23.608: exit 0; `POST /shows -> 201 in 75 ms`; the first payment staged
  (`202`), the retry `201` with the ticket, `chargeCount 1`, `recoveredFromTimeout true`, `settledBy
  "retry"`; result `sold_out`, 432 of 432 sold, `secondTicketsRefused 0`, `chargedTwice 0`,
  `checkComplete true`, `durationWallMs` 33543; all 10 checks "ok".
- `node scripts/headers.mjs http://localhost:8787/` (14:02:30): `200` with the dev build's CSP, the
  same as M6's, exit 0. On `/api/v1/status`: `cache-control: no-store`, `x-content-type-options:
  nosniff` and `cross-origin-resource-policy: same-origin`, and no CSP (exit 1, as written).
- `WRANGLER_SEND_METRICS=false npx wrangler deploy --dry-run` (14:02:44 to 14:02:49): as it is, exit
  1, `game/dist` does not exist; with a temporary stand-in `game/dist` (the dev page and the
  production `_headers`), exit 1, "The Docker CLI is needed to build the configured image before
  deploying (even in dry-run mode)"; a temporary copy of the config without its `containers` block,
  exit 0: "Total Upload: 60.86 KiB / gzip: 16.80 KiB" (58.24 KiB in the first review's re-run), the
  bindings listed, "--dry-run: exiting now." The stand-in and the copy were then deleted.
- The object's own lines in `wrangler dev`'s output: "waking the engine (early wake)", "the engine
  is ready, 10 ms after the start call", "a show ended (0 running)", then "stopping the engine: no
  show for 5 minutes" and "the engine has stopped (exited, stopped: no show for 5 minutes), awake 341
  s", with no request after the headers check. Its SQLite, read read-only at 14:02:56 and again after
  the stop (14:07:27): one wake, an early wake from 14:01:39.719 (ready 10 ms later, `show_ran` 1) to
  14:07:21.104, `idle`, "exited", last seen by the alarm that stopped it at 14:07:21.100, 5 min 0.008
  s after the visitor's show ended by its row; and the one visitor show, from 14:01:44.504 (the
  `201`'s arrival) to 14:02:21.092, 3 ms after the engine logged its end (14:02:21.089).
- `node scripts/check-log.mjs` with the object's own visitor hash (read as in the first review's
  re-run) and with `play.mjs`'s secrets, on the complete logs (14:07:58): `wrangler dev`'s output
  (87 lines) and the dev engine's log (147 lines, ending with Maven's lines about the stop), none of
  the 8 values. A scratch copy of the engine log with the hash appended gave "FOUND the visitor
  hash". As before, `wrangler dev`'s output had its own lines per request (50) and banner lines with
  `127.0.0.1:8787` (13), and the engine's log the designed once-per-start line and the embedded
  PostgreSQL's two loopback listen lines.
- Stopped by the process ids started (each recorded when it started): at 14:07:32.340 the wrangler
  process of `wrangler dev` (the rest of its tree, workerd, esbuild, node, `cmd` and the shells, had
  exited by 14:07:35); at 14:07:37.943 the dev engine's JVM, after which its Maven JVM and `cmd`
  exited (Maven: "Process terminated with exit code: -1"); then its PostgreSQL, `pg_ctl -D <its data
  folder> -m fast stop` at 14:07:45 ("server stopped"). At 14:07:50 none of those ids was alive, no
  process named the run's folders, and nothing answered on 8787, 18080, 8081, 8090 or 8080 (Node
  `fetch`). The two folders this run's `wrangler dev` made under `.wrangler/tmp` were removed.

### Third review of M6 (2026-12-05): passed; its four problems reproduced, then fixed

An independent review re-ran every "Done when" check of M6 on a clean build of 177143e and passed
M6. Its numbers: the engine's 247 tests and 1 integration test, 0 failures (14:13:05 to 14:18:13);
121 Vitest tests, the typecheck and the 25 node tests passed; through `wrangler dev`, with the dev
engine on 18080, `play.mjs` played a whole show (10 checks `ok`), the object ended the visitor's show
3 ms after the engine's end, and the idle stop came 5 min 0.016 s after it; the three dry runs gave
what "Second review of M6" records; the log check found none of the 8 values. The 12 guard removals
recorded under "Second review of M6" gave the same results again. It read every await in
`worker/src/engine-host.ts` and found each one deciding on the state after it. It reported four
problems, left open at first because the build run's two fix rounds were used, then fixed in a third
round the same day (below). Its tests, `worker/test/ReviewStatsReportFailures.test.ts`, stayed
untracked until then, so not among the 121. Run here from PowerShell: that file alone, started
14:45:43, 4 tests, 3 failed and 1 passed (the control, test 2); the committed tests with that file
excluded (`npx vitest run --exclude worker/test/ReviewStatsReportFailures.test.ts`), started
14:45:44, 10 files, 121 passed. Logs: `.tools/m6f-review-tests.log`, `.tools/m6f-suite-committed.log`,
and the review's `.tools/vm6c-*`.

1. Should-fix: a failed refresh of the stats copy (`GET /engine/stats`, which reads the report
   through `readReport()`) adds to the same count of failed reports as the alarm's rule of three
   failed reports in a row. While reports fail the copy never gets newer, so each engineer-view poll
   (every 5 s while a show runs) reads and fails again: two failed polls and one failed alarm report
   stop the engine as `reports_failed` and cut every running show short (`201`, then `404`). Section
   9 gives that rule to the alarm's reports, a minute apart. The review's test 1 shows it with a 13 s
   report outage; its test 2, the same outage with no engineer view open, passes.
2. Minor: the refresh of the stats copy is not single-flight. Five `/engine/stats` requests that
   arrive while a refresh is on its way read five reports (test 3), against Section 9's "refreshed
   at most every 5 s"; while reports fail, each read adds to item 1's count.
3. Minor: a show whose `201` never reaches the object (the engine made it, then `forward()` answers
   `500`) is not counted against the visitor's hour, nor is its replayed `201` on a retry with the
   same key. Until the next report lists the show, a new Join can make an 11th show in the hour
   (test 4). The corner accepted under "Second review of M6" is the opposite one: one stricter,
   never looser.
4. Minor: five guards have no test that fails without them (with each removed alone in a scratch
   copy, all 121 tests passed): `createShow`'s wake check after its wait, the key de-duplication of
   Joins on their way, `probe`'s same-wake check, `stats`'s check for a stop in progress, and
   `/status`'s skip of the readiness probe during a stop. This file did not claim them tested.
   (Corrected when fixed: this item said that the second review's fix added all five. By `git log
   -S`, the probe's check, the stats check and the `/status` skip came with M6's build (6803030), the
   wake check after the wait with the first review's fix (d905e29), and only the key de-duplication
   with the second's (177143e).)

The review's scratch sketches of fixes for items 1 to 3 made its four tests pass together with the
121 (125 of 125, `.tools/vm6c-fix-sketch.log`); they were not applied.

Reproduced on HEAD (cc52850) before any change, from PowerShell (all times +08:00, on this machine;
logs `.tools/m6r3-*`): at 14:58:43 the review's file, 4 tests, 3 failed with the review's values
(test 1 `{ poll: 404, signals: [ 15 ], stopReason: "reports_failed" }`; test 3 `reads` 5 and
`reachedEngine` 5; test 4 `{ lost: 500, eleventh: 201, visitorShows: 11 }`) and the control passed;
at 14:58:52 the committed tests, 10 files, 121 passed; and from 14:59:18, each of item 4's five
guards undone alone in a scratch copy under `.tools/` (never the tree): 121 passed each time.

Fixed in `worker/src/engine-host.ts`:

1. The rule of three failed reports in a row counts the alarm's own reads, a minute apart, as
   Section 9 says. `readReport()` is told who reads: a failed refresh of the stats copy changes
   nothing and logs nothing, and a good report, whoever read it, still starts the count again (the
   engine did report). The comment of `HOST.failedReportsStop` in `settings.ts` says so. (Corrected
   after M6's fourth review: the alarm's reads were not always a minute apart. Once a time the stats
   copy projected had passed, the alarm ran a second after each failed read, so three failed reads
   could take about 2 s. Fixed then, under "Fourth review of M6"; and after M6's fifth review, the
   case of an alarm planned for a stop that was put off before it ran, under "Fifth review of M6".)
2. `GET /engine/stats` refreshes the copy one read at a time: a request that comes while a refresh
   is on its way waits for that read and reads no report of its own; and no read begins within 5 s
   of one that failed (while reports fail the copy does not get newer, and every poll read again).
   After a good read the copy's own age decides, as before: a first version that paused 5 s after
   any read failed `cpu.test.ts`, which measures 1,000 report reads with the fake clock standing
   still ("unexpected 503", 15:09). In memory: no read outlives the instance. Found while fixing it: `/engine/stats`
   checked for a stop only before its refresh, so a refresh that came back after a stop began
   answered `200` with the stopping engine's numbers. It now decides on the wake as it is after the
   refresh (`503 engine_asleep`).
3. A Join whose answer was lost goes on counting against the visitor after its request is answered:
   one that got no answer (the connection broke, or the 30 s ran out; `forward()` now says which) or
   a `201` whose show id could not be read (a body that broke off now gets `500 internal_error` and
   a log line). It counts as a show of the visitor's hour, and against the day as a show running since
   it was forwarded, until the object knows whether its show was made: a report asked after the
   loss, which lists the show (running, or among the ended shows of the last 10 minutes) if the
   engine made it, and then counts it; a `201` for its key, which now counts when it is a replay too
   (once per show: `ON CONFLICT (show_id) DO NOTHING` keeps a show counted already as it is); or its
   container's exit (a show it made ended with the container, and the visitor never got it; a Join
   whose container exited while it was on its way does not start counting). Whether a report was
   asked after the loss is decided by the object's count of Join starts and ends
   (`creationEvents`), not by the clock. Joins on their way now count against the day too, from when
   they are forwarded (a few milliseconds, usually).
4. The five guards stay, each with a test that fails with it alone undone. `/status`'s skip of the
   readiness probe during a stop is not harmless, as the review thought: `probe()` would mark nothing
   then, but the probe itself goes to the stopping engine (often one stopped for not answering
   readiness in 90 s), and the page's `/status` waits for its answer, up to the management port's 5 s.
   With the skip undone alone (20:34:32), its test got `{ atOnce: false, probes: 1, engine:
   "restarting" }` where `{ atOnce: true, probes: 0 }` is expected. A comment at the check says why
   it stays.

`ARCHITECTURE.md` says what changed and why: Section 4, A show, step 4 (a replay counts a show not
counted yet); Section 5, As built in M6 (`/engine/stats` and `/status` while stopping, Joins against
the day, lost ones going on); Section 9 (the alarm's item 3, the stats copy, and "Joins whose answer
was lost", with what is accepted); Section 10's visitor limits; Section 12's Worker tests.

The tests: the review's four, kept as written and now committed, and 17 new ones in
`engine-host.test.ts`, 11 under "the engine report's failures, the stats copy and lost answers (M6's
third review)" and 6 under "guards that M6's third review found with no test". On cc52850's
`worker/src`, in a scratch copy with the working tree's tests (`.tools/m6r3-head-src.mjs`, 20:23:26;
the tree was not touched), 14 of the 142 failed: the review's 3, and 11 new ones with the old code's
values (with the view open the alarm stopped the engine at T0 + 124 s, not at its third failed read
at T0 + 244 s; 7 report reads for 7 polls, where 4; 2 reads with a refresh on its way, where 1; after
a lost answer the visitor's next Join made a `201` where `429`, whether the connection broke before
the engine read the Join, after it answered, or in the `201`'s body, after a report asked before the
loss, and against the day; a replay not counted, 8 shows where 9; and `200` from `/engine/stats`
whose report came back after a stop began, where `503 engine_asleep`). The 6 that pass there test what cc52850 already does: item 4's five
guards, and that a Join whose container exited on its way does not go on counting (cc52850 counts no
lost Join at all).

Then each guard of the fix, and each of item 4's, was undone alone in a scratch copy of the fixed
code (`.tools/m6r3-mutate.mjs`, 18 removals, 20:19:42 to 20:20:31, and again on the final code from
20:27:51 to 20:28:39 with the same failures): with none undone, 142 passed; each removal failed the
tests written for it. Item 4's guards: the wake check after the wait, the key de-duplication, the
probe's check and the `/status` skip one test each, the stats check two (before and after the
refresh). Item 1: the review's test 1 and the new outage test. Item 2: no single read, the review's
test 3 and the waiting test; no pause after a failed read, the 5 s test; answering on the wake read
before the refresh, the after-a-stop test. Item 3: a replay not counted, or a lost Join still counted
beside the counted replay, the replay test; no answer not taken as lost, 5 tests; an unreadable `201`
not taken as lost, the body test; a lost Join kept though its container exited on its way, kept after
the exit, kept after a report, or settled by a report asked before the loss, one test each; lost and
on-their-way Joins left out of the day, the day test. The review's test 4 fails on no single
removal: after its retry with the same key, its Join with a new key is refused either way, by the
lost Join or by the replay's count, and the new tests check each alone.

Accepted, not fixed:

- A lost Join that made no show keeps the visitor's limit stricter by one until the next report,
  about a minute while awake (its test: "counts a lost Join that made no show only until the next
  report"). Like the corner accepted under "Second review of M6", stricter, never looser.
- Two rare cases still let the hour miss a show until a later report lists it: a show the engine
  was still making when the object stopped waiting for its answer (the 30 s ran out, or the
  connection broke first) may be missing from the first report asked after the loss; and a
  restarted object (a deploy, an eviction) forgets its lost Joins, whose shows its next report
  counts. Neither has a test.
- A retry with the lost Join's own key after a report has counted its show gets `429`, since the
  object cannot tell which counted show is that key's; a test asserts it ("Found in M6", for M10 and
  M11).

All of M6's "Done when" checks again, on the fixed code:

- `npm test -- --reporter=default` from PowerShell, started 20:29:55.960: 11 test files, 142 tests
  passed, Vitest's duration 2.21 s; then `npm run typecheck`: exit 0. The CPU lines (Node v26.3.1,
  win32 x64): the dearest mean `POST /shows`, 0.359 ms CPU and 0.308 ms wall; `GET /engine/stats`
  with a report read 0.313 ms CPU; the slowest single run 14.1 ms of wall time (an alarm), and the
  first request of the process 21.7 ms. The files as committed differ from that run's only in this
  file and `ARCHITECTURE.md`; on them, started 20:39:04: 142 tests passed, 2.22 s, and `npm run
  typecheck` exit 0 (the dearest mean `POST /shows`, 0.390 ms CPU; the slowest single run 13.1 ms,
  an alarm; the first request 22.4 ms).
- The engine (`engine/`), `shared/` and `scripts/` are unchanged since d905e29 (`git diff --stat
  d905e29` on them, the working tree included, prints nothing), so `.\mvnw.cmd -B clean verify` was
  not run again. Its last run on this machine was the third review's own, on 177143e (14:13:05 to
  14:18:13, 247 tests and 1 integration test, 0 failures), and the dev engine below ran from those
  unchanged sources.
- `node --test "scripts/tests/*.test.mjs"` (20:30:06): 25 tests, 25 passed.
- `npx wrangler dev --help` (20:30:10): no option mentions containers or Docker (the same text as in
  the second review's re-run).
- 8787, 18080, 8081, 8090 and 8080 did not answer (20:30:22, Node `fetch`). The dev engine on 18080,
  from a `.cmd` file under `.tools/` (started 20:30:24): "Tomcat started on ports 18080 (http), 8090
  (http)", "Tomcat started on port 8081 (http)", "Started EngineApplication in 1.849 seconds";
  readiness `UP` at 20:30:33.759.
- `node scripts/make-headers.mjs --dev --out worker/dev-assets/_headers` (20:30:44), then
  `WRANGLER_SEND_METRICS=false npx wrangler dev -c wrangler.dev.jsonc --var
  ENGINE_URL:http://localhost:18080 --persist-to <a new folder under .tools/>`: "Ready on
  http://127.0.0.1:8787" at 20:30:52, with the same bindings as in M6.
- The reach script (20:31:03): `GET /api/v1/status` `200` with `engine: "asleep"`; `POST
  /api/v1/wake` `200 {"engine":"ready","prewake":true}`; `GET /api/v1/engine/stats` `200` with the
  engine report's stats; a foreign `Origin` `403 forbidden_origin` on `/wake` and on `/shows`; `GET
  /api/v1/test/crowds` `404`; `OPTIONS /api/v1/shows` `405` with `Allow: POST`.
- `node scripts/play.mjs http://localhost:8787 --report http://localhost:8081 --secrets <file>`,
  20:31:07.750 to 20:31:56.488: exit 0; `POST /shows -> 201 in 82 ms`; the first payment staged
  (`202`), the retry `201` with the ticket, `chargeCount 1`, `recoveredFromTimeout true`, `settledBy
  "retry"`; result `sold_out`, 432 of 432 sold, `secondTicketsRefused 0`, `chargedTwice 0`,
  `checkComplete true`, `durationWallMs` 43187; all 10 checks "ok".
- `node scripts/headers.mjs http://localhost:8787/` (20:32:01): `200` with the dev build's CSP, the
  same as M6's, exit 0. On `/api/v1/status`: `cache-control: no-store`, `x-content-type-options:
  nosniff` and `cross-origin-resource-policy: same-origin`, and no CSP (exit 1, as written).
- `WRANGLER_SEND_METRICS=false npx wrangler deploy --dry-run` (20:32:07 to 20:32:12): as it is, exit
  1, `game/dist` does not exist; with a temporary stand-in `game/dist` (the dev page and the
  production `_headers`), exit 1, "The Docker CLI is needed to build the configured image before
  deploying (even in dry-run mode)"; a temporary copy of the config without its `containers` block,
  exit 0: "Total Upload: 65.41 KiB / gzip: 18.12 KiB" (60.86 KiB in the second review's re-run;
  this round's code), the bindings listed, "--dry-run: exiting now." The stand-in and the copy were
  then deleted.
- The object's own lines in `wrangler dev`'s output: "waking the engine (early wake)", "the engine
  is ready, 11 ms after the start call", "a show ended (0 running)", then "stopping the engine: no
  show for 5 minutes" and "the engine has stopped (exited, stopped: no show for 5 minutes), awake 350
  s", with no request after the headers check. Its SQLite, read read-only at 20:32:21 and again after
  the stop (20:37:02): one wake, an early wake from 20:31:03.980 (ready 11 ms later, `show_ran` 1) to
  20:36:54.149, `idle`, "exited", last seen by the alarm that stopped it at 20:36:54.145, 5 min 0.005
  s after the visitor's show ended by its row; and the one visitor show, from 20:31:07.912 (the
  `201`'s arrival) to 20:31:54.140, 3 ms after the engine logged its end (20:31:54.137).
- `node scripts/check-log.mjs` with the object's own visitor hash (read as in the earlier re-runs)
  and with `play.mjs`'s secrets, on the complete logs (20:37:32): `wrangler dev`'s output (95 lines)
  and the dev engine's log (147 lines, ending with Maven's lines about the stop), none of the 8
  values. A scratch copy of the engine log with the hash appended gave "FOUND the visitor hash" (the
  copy was then deleted). As before, `wrangler dev`'s output had its own lines per request (58) and
  banner lines with `127.0.0.1:8787` (13), and the engine's log the designed once-per-start line and
  the embedded PostgreSQL's two loopback listen lines.
- Stopped by the process ids started (each recorded when it started): at 20:37:07.848 the wrangler
  process of `wrangler dev` (the rest of its tree had exited by 20:37:16); at 20:37:10.867 the dev
  engine's JVM, after which its Maven JVM and `cmd` exited (Maven: "Process terminated with exit
  code: -1"); then its PostgreSQL, `pg_ctl -D <its data folder> -m fast stop` at 20:37:13 ("server
  stopped"). At 20:37:16 none of those ids was alive and no process named the run's folders; at
  20:37:20 nothing answered on 8787, 18080, 8081, 8090 or 8080 (Node `fetch`). The two folders this
  run's `wrangler dev` made under `.wrangler/tmp`, and its PostgreSQL's data folder, were removed.

### Fourth review of M6 (2026-12-05): passed; its five problems reproduced, then fixed

An independent review re-ran every "Done when" check of M6 on 16087e8 and passed M6, with no
must-fix. Its numbers matched this file's: 142 Vitest tests and the typecheck, the 25 node tests,
`wrangler dev --help` with no container switch, a whole show through `wrangler dev` with the dev
engine on 18080 (10 checks `ok`, 432 of 432 sold), the dev CSP, the three dry runs (65.41 KiB without
the `containers` block), the idle stop 300.016 s after the show's end, and none of the 8 values in
the logs. The engine's clean verify passed on its second run; its first (20:42:15 to 20:47:23)
failed one test (problem 2). It reported two should-fix and three minor problems, fixed in a fourth
round on 2026-12-05 and 2026-12-06 (below). Its test file,
`worker/test/ReviewIdleAlarmReportFailures.test.ts`, is committed as written.

1. Should-fix: the alarm's failed reports were not always a minute apart. `nextAlarmAt` planned from
   the stats copy, which a failed report leaves as it was, so once a time the copy projected (an
   idle stop, 2 min after a wake with no show or 5 min after the last show, or a drain's grace) had
   passed, every alarm after a failed read ran a second after the one before. Three failed reads
   then took about 2 s and stopped the engine as `reports_failed` under a show made since the
   copy's report (`201`, then `404`), against Section 9's item 3 and fix 1 of "Third review of M6"
   ("a minute apart"). By the review, there since M6's build (6803030).
2. Should-fix: the engine's paying model run
   (`SeatModelTests.randomSequencesWithPaymentsCallbacksAndTheReconcilerMatchTheModel`) was flaky.
   `PaymentReconciler.reconcileOnce` settles the payments it leased in the order `UPDATE ...
   RETURNING` gives them, which the subquery's `ORDER BY next_check_at` does not fix, and
   `PaymentModel.reconcile` settles them by `nextCheckAt`, so a run that sold two seats could list
   them in the other order. The review's first clean verify failed so (sequence seed
   -8961474259475973461, step 14: the model sold seat 3, then seat 1; the engine seat 1, then seat
   3); it counted 1 failure in 23 runs. Test code, unchanged since d905e29.
3. Minor: three behaviours of 16087e8 had no test that failed without them: a good report read by
   the stats refresh starting the alarm's count of failed reports again; the 5 s pause after a
   failed refresh holding for its wake only; and a refresh that throws counting as failed.
4. Minor: a `429 visitor_hourly_limit` caused only by an earlier lost Join that made no show gave a
   `Retry-After` counted from the visitor's oldest counted show (590 s in its test), while the
   refusal lasted only until the next report (a new key was accepted from T0 + 64 s).
5. Minor: `ARCHITECTURE.md` Section 10 called the visitor limits exact "but for the rare cases
   accepted in Section 9, 'Joins whose answer was lost'", which left out the second review's
   accepted corner (a Join on its way counted twice). Only this file described it.

Reproduced on 16087e8 before any change (all times +08:00, on this machine; logs `.tools/m6r4-*`):
on 2026-12-05 at 21:18:03, the review's file alone, 3 tests: 2 failed with its values (test 1 read
reports at T0 + 64, 120, 121 and 122 s, test 2 at 310, 311 and 312 s, both
`{ poll: 404, signals: [ 15 ], stopReason: "reports_failed" }`) and the control passed; at
21:18:09, the paying model test with `-Dseatrush.seed=-8961474259475973461`: exit 1, with the
review's step 14; at 21:28:38, the review's scratch script for item 3
(`.tools/vm6d-scratch-run.mjs`), with none of the three behaviours undone and with each undone
alone: 2 failed | 143 passed (145) each time, the 2 being the review's own tests; at 21:28:49, the
review's `Retry-After` test (copied in, then deleted): 1 passed, `429` with `Retry-After` 590, and
a new key accepted from T0 + 64 s. On 2026-12-06 at 02:00:16, `git show 16087e8:ARCHITECTURE.md`:
"twice" appears only in D35 and in the money and seat counts, and Section 10's row names only "Joins
whose answer was lost".

Fixed:

1. `worker/src/host-rules.ts`: `nextAlarmAt` is told how many of the alarm's reports have failed in a
   row (`failedReports`, which `alarmTime` in `engine-host.ts` passes). After a failed report the
   next alarm is a minute later: the times projected from the copy (the idle stop, a drain's grace)
   wait for a good report, and so does the 45-minute drain's start, which every request begins as
   well (a test has a Join meet the drain while reports fail). Only a stop that needs no report (3
   h, the 10-minute rule, a drain's 30 minutes) comes sooner, and `decideStop` now checks those
   before the three failed reports, so that alarm records the stop under its own rule and a
   `reports_failed` stop always rests on reads a minute apart (not when a stop the alarm was
   planned for was put off before it ran, until "Fifth review of M6", item 1, was fixed). The
   behaviour changed, not the wording: Section 9 says "a minute apart", which is now what the alarm
   does. Its cost: while reports fail, an idle stop or a drain's end waits for the alarm's next
   good report. The comment of `HOST.failedReportsStop` (`settings.ts`) says so.
2. In the model test, not in the engine. The sales of one reconciler run are independent: a hold has
   one live payment (`payments_one_live_per_hold`), a buyer one held seat (`seats_one_hold_per_buyer`),
   and a sale needs the seat's current hold (`SELL`: `hold_id = :holdId AND status = 'HELD'`), so the
   sales of one run are of different seats for different buyers, and none changes another's outcome;
   the payment path's only seat change is the sale (`PaymentService` calls `seats.sell` only); and in
   the test they share the step's show time. So the stream can differ from the model's only in the
   order of the `SOLD` changes of different seats, which the engine does not promise (Section 6.3
   orders each seat's own changes, by commit), and a reader ends with the same seats either way.
   Settling in the model's order would need the lease to give back each payment's old
   `next_check_at` (it sets a new one) and a tie-break for payments made in the same millisecond (the
   model's is its list order, and the table has no column for it), all to fix an order nothing
   reads. So a reconcile step's new changes, the model's and the engine's, are compared in seat order
   (a stable sort, so one seat's own changes keep theirs), with a comment in `step()` saying why;
   every other step compares in stream order as before. A new test,
   `aPayingSequenceWhoseReconcilerSellsTwoSeatsInOneRunMatchesTheModel`, runs the review's sequence
   with its seed and checks that its step 14 matched. `ARCHITECTURE.md` 6.4 says the run's order is
   not fixed, and Section 12 why the test compares so.
3. Tests for the three behaviours (below), each failing with its behaviour undone.
4. `worker/src/engine-host.ts`, `visitorLimit`: a refusal's `Retry-After` is the earliest the refusal
   may end. With 10 counted shows, when the oldest of them leaves the hour (it was a later one's
   time when Joins not counted yet came on top, as with a Join on its way that a report had already
   counted). When Joins not counted yet (on their way, or lost) tip the count, the object learns
   within about a minute whether they made shows (a report the alarm asks for, a minute apart while
   awake; a Join on its way is answered within 30 s), so it is a minute at most, or sooner if a
   counted show leaves the hour first; a retry then is let through, or told when the hour frees.
   Found while fixing it: the day's refusal had the same flaw (a lost Join counted as running since
   it was forwarded can tip 29 min 30 s over the 30 minutes, and the answer said 00:00 UTC). It
   follows the same rule now, its `reopensAt` too: 00:00 UTC once the counted shows alone use up the
   day, else a minute at most. (Not while a counted show that the engine had already ended still
   counted as running, until "Fifth review of M6", item 2, was fixed: the day's 00:00 UTC now rests
   on the show time that no report can take back.)
5. `ARCHITECTURE.md` Section 9 ("Joins whose answer was lost") describes the counted-twice corner, and
   Section 10's row names each accepted case, stricter or looser. A test now asserts the corner.

`ARCHITECTURE.md` says what changed and why: Section 5, As built in M6 (the refusals' `Retry-After`
and `reopensAt`); 6.4, step 2 (the reconciler's order); Section 9 (item 3, the minute after a failed
report and the stop order; the counted-twice corner; the refusals' `Retry-After`); Section 10's
visitor limits; Section 12 (the Worker tests and the model test).

The tests: the review's three, kept as written and now committed; in `host-rules.test.ts`, "records a
stop that needs no report under its own rule, though 3 reports failed" and "after a failed report,
reads again a minute later; only a stop that needs no report comes sooner"; in `engine-host.test.ts`,
under "the alarm's failed reports a minute apart, the stats refresh and the limits' Retry-After (M6's
fourth review)", 9 new ones (a report outage across the 45-minute drain's start, read at T0 + 44:04,
45:04 and 46:04; a good report read by the view resetting the count; the pause after a failed refresh
for its wake only; a refresh that throws counting as failed; `Retry-After` 60 after a lost Join that
made no show, then a `201` at T0 + 70 s; 530 after one that made a show, once counted; the day's
refusal, `Retry-After` 60 and `reopensAt` a minute away, then a `201` or 00:00 UTC; the
counted-twice corner at 9 counted shows, `429` with 60, then `201`s once the Join's own `201` is
read; and the same at 10, 535 s, when the oldest counted show leaves the hour). The second review's
test of a Join on its way now expects `Retry-After` 60 where it expected 596 (the earliest the
refusal may end), and 596 after the `201`. In `SeatModelTests`, the fixed-seed test.

Before and after, on 2026-12-06 (all times +08:00; logs `.tools/m6r4-*`):

- On 16087e8's `worker/src`, in a scratch copy with the working tree's tests (`.tools/m6r4-old-src.mjs`,
  02:21:33; the tree was not touched), 11 of the 156 failed: the review's 2, with its values; the 2
  new `host-rules` tests (`reports_failed` where `no_show_requests`; the next alarm at T0 + 1 s where
  T0 + 60 s); and 7 in `engine-host`, with the old code's values: reads at T0 + 44:04, 45:00 and
  46:00 where 44:04, 45:04 and 46:04; `Retry-After` 590 after a lost Join, whether it made a show or
  not, where 60; the day's refusal 57555 s and `reopensAt` 00:00 UTC where 60 s and a minute away;
  535 for the counted-twice corner at 9 shows where 60, and 595 at 10 where 535; and the second
  review's test, 596 where 60. The 3 tests of problem 3 pass there: they test what 16087e8 already
  does. (A run at 02:06:03, before the test at 10 shows was added: 10 of 155.)
- Each part of the fix, and each of problem 3's three behaviours, undone alone in a scratch copy of
  the fixed code (`.tools/m6r4-mutate.mjs`, 10 removals, 02:21:36 to 02:22:06): with none undone,
  156 passed; each removal failed at least the test written for it. A good report read by the
  refresh not resetting the count, the pause after a failed refresh ignoring the wake, and a
  throwing refresh not counted as failed: one test each. `nextAlarmAt` ignoring the failures: 4
  (the review's 2, the drain-start outage and the plan test); the 45-minute drain's start planned
  after a failure: 2; `alarmTime` passing 0 failures: 3; the old stop order: 1; the hour's old
  `Retry-After`: 5 (the second review's test, both lost-Join tests, the corner at 9 and at 10); with
  10 counted shows, a later show's time again: 1 (the test at 10); the day's old answer: 1.
- `SeatModelTests`: the fixed-seed test failed before the comparison changed (01:48:10, the review's
  step 14) and passed after it (01:48:52). The paying model test alone with the review's seed
  (`-Dseatrush.seed=-8961474259475973461`), 5 runs from 01:53:14 to 01:54:13: each exit 0, 31
  steps matched. With fresh master seeds, 30 runs from 01:54:13 to 01:57:57 and 01:58:22 to
  02:05:44: each exit 0, 300 sequences, none failed (the seeds are in `.tools/m6r4-model-fresh.txt`
  and `-fresh2.txt`). Those 30 alone would not show the fix: at 1 failure in 23, 30 runs all pass
  about one time in four. The fixed-seed test does, since the sequence failed on every run of it
  before.

All of M6's "Done when" checks again, on the fixed code (2026-12-06). `worker/src` and the engine
ran in them as committed; only the test at 10 shows was added after the play run, and the whole
Vitest suite was run again then:

- `npm test -- --reporter=default` from PowerShell, started 02:21:16.906: 12 test files, 156 tests
  passed, Vitest's duration 2.52 s; then `npm run typecheck` (02:21:20): exit 0. The CPU lines (Node
  v26.3.1, win32 x64): the dearest mean `POST /shows`, 0.469 ms CPU and 0.360 ms wall; the slowest
  single run 14.2 ms of wall time (an alarm), and the first request of the process 26.2 ms. (At
  02:05:48, before the test at 10 shows was added: 155 passed, the typecheck exit 0, the first
  request 33.0 ms.) The test files, typechecked with the third round's scratch config, gave the same
  7 errors of Node's and Workers' types as then (02:22:58), none in this round's code.
- The engine changed in its tests only (`SeatModelTests`): `.\mvnw.cmd -B clean verify` after `.
  .\scripts\env.ps1`, 02:07:06.733 to 02:12:36.202: BUILD SUCCESS, 248 tests and 1 integration test,
  0 failures (Maven's total 05:28 min); the paying model run's master seed -3099102636352689471,
  the seat-only run's -4005695991290365209.
- `node --test "scripts/tests/*.test.mjs"` (02:06:55): 25 tests, 25 passed.
- `npx wrangler dev --help` (02:07:12): no option mentions containers or Docker (the same text as in
  the review's run).
- 8787, 18080, 8081, 8090 and 8080 did not answer (02:07:21, Node `fetch`). The dev engine on 18080,
  from a `.cmd` file under `.tools/` (started 02:12:50): "Tomcat started on ports 18080 (http), 8090
  (http)", "Tomcat started on port 8081 (http)", "Started EngineApplication in 1.962 seconds";
  readiness `UP` at 02:12:59.486.
- `node scripts/make-headers.mjs --dev --out worker/dev-assets/_headers` (02:13:05), then
  `WRANGLER_SEND_METRICS=false npx wrangler dev -c wrangler.dev.jsonc --var
  ENGINE_URL:http://localhost:18080 --persist-to <a new folder under .tools/>`: "Ready on
  http://127.0.0.1:8787" at 02:13:09, with the same bindings as in M6.
- The reach script (02:13:24): `GET /api/v1/status` `200` with `engine: "asleep"`; `POST
  /api/v1/wake` `200 {"engine":"ready","prewake":true}`; `GET /api/v1/engine/stats` `200` with the
  engine report's stats; a foreign `Origin` `403 forbidden_origin` on `/wake` and on `/shows`; `GET
  /api/v1/test/crowds` `404`; `OPTIONS /api/v1/shows` `405` with `Allow: POST`.
- `node scripts/play.mjs http://localhost:8787 --report http://localhost:8081 --secrets <file>`,
  02:13:30.007 to 02:14:07.376: exit 0; `POST /shows -> 201 in 84 ms`; the first payment staged
  (`202`), the retry `201` with the ticket, `chargeCount 1`, `recoveredFromTimeout true`, `settledBy
  "retry"`; result `sold_out`, 432 of 432 sold, `secondTicketsRefused 0`, `chargedTwice 0`,
  `checkComplete true`, `durationWallMs` 31162; all 10 checks "ok".
- `node scripts/headers.mjs http://localhost:8787/` (02:14:14): `200` with the dev build's CSP, the
  same as in the review's run, exit 0. On `/api/v1/status`: `cache-control: no-store`,
  `x-content-type-options: nosniff` and `cross-origin-resource-policy: same-origin`, and no CSP
  (exit 1, as written).
- `WRANGLER_SEND_METRICS=false npx wrangler deploy --dry-run` (02:14:25 to 02:14:30): as it is, exit
  1, `game/dist` does not exist; with a temporary stand-in `game/dist` (the dev page and the
  production `_headers`), exit 1, "The Docker CLI is needed to build the configured image before
  deploying (even in dry-run mode)"; a temporary copy of the config without its `containers` block,
  exit 0: "Total Upload: 66.83 KiB / gzip: 18.58 KiB" (65.41 KiB in the review's run; this round's
  code), the bindings listed, "--dry-run: exiting now." The stand-in and the copy were then deleted.
- The object's own lines in `wrangler dev`'s output: "waking the engine (early wake)", "the engine
  is ready, 11 ms after the start call", "a show ended (0 running)", then "stopping the engine: no
  show for 5 minutes" and "the engine has stopped (exited, stopped: no show for 5 minutes), awake 340
  s" (seen 02:19:04.547), with no request after the headers check. Its SQLite, read read-only at
  02:14:40 and again after the stop (02:19:09): one wake, an early wake from 02:13:24.684 (ready 11
  ms later, `show_ran` 1) to 02:19:04.370, `idle`, "exited", last seen by the alarm that stopped it
  at 02:19:04.366, 5 min 0.007 s after the visitor's show ended by its row; and the one visitor
  show, from 02:13:30.157 (the `201`'s arrival) to 02:14:04.359, 1 ms after the engine logged its
  end (02:14:04.358).
- `node scripts/check-log.mjs` with the object's own visitor hash (read from its SQLite, as in the
  earlier re-runs) and with `play.mjs`'s secrets, on the complete logs (02:19:40): `wrangler dev`'s
  output (84 lines searched) and the dev engine's log (147 lines, ending with Maven's lines about
  the stop), none of the 8 values. A scratch copy of the engine log with the hash appended gave
  "FOUND the visitor hash" (the copy was then deleted). As before, `wrangler dev`'s output had its
  own lines per request (47) and banner lines with `127.0.0.1:8787` (13), and the engine's log the
  designed once-per-start line and the embedded PostgreSQL's two loopback listen lines.
- Stopped by the process ids started (each recorded when it started): at 02:19:14.327 the wrangler
  process of `wrangler dev` (its start script then logged the exit); at 02:19:17.351 the dev
  engine's JVM, after which its Maven JVM and `cmd` exited (Maven: "Process terminated with exit
  code: -1"); then its PostgreSQL, `pg_ctl -D <its data folder> -m fast stop` at 02:19:20 ("server
  stopped"). At 02:19:22 none of those ids was alive and no process named the run's folders; at
  02:19:26 nothing answered on 8787, 18080, 8081, 8090 or 8080 (Node `fetch`). The two folders this
  run's `wrangler dev` made under `.wrangler/tmp`, and its PostgreSQL's data folder, were removed.

### Fifth review of M6 (2026-12-06): passed; its four problems reproduced, then fixed

An independent review re-ran every "Done when" check of M6 on a clean build of 763f98d and passed
M6. Its numbers: the engine's 248 tests and 1 integration test, 0 failures (02:29:06 to 02:34:33);
156 Vitest tests, the typecheck and the 25 node tests passed; through `wrangler dev`, with the dev
engine on 18080, `play.mjs` played a whole show (10 checks `ok`, 432 of 432 sold); the dry run
without the `containers` block gave 66.83 KiB, as recorded; the idle stop came 300.004 s after the
show's end; the log check found none of the 8 values. The fourth round's claims reproduced exactly
(11 of the 156 failing on 16087e8's `worker/src`; each of the 10 removals failing its tests). It
found the change to `SeatModelTests` sound: the sales of one reconciler run are of different seats,
and the test still catches a missing, extra or wrong sale and any change in one seat's own order.
It reported two should-fix and two minor problems, left open at first, since the session that
recorded the review had used its two fix rounds, then fixed in a later round the same day (below).
The review rated them should-fix, as the earlier reviews rated the same rule and the same
`Retry-After` flaw; it noted that, read literally, a false claim in this file would make them
must-fix. The first two made sentences of this file untrue in a corner (the fourth review's Status
entry and its fixes 1 and 4): those were marked when the review was recorded, and now say what was
fixed. Its tests, `worker/test/ReviewPlannedStopAndDayRefusal.test.ts`, are committed as written.
When the review was recorded (6bd0d2e), run here from PowerShell: that file alone, started
03:01:38, 2 tests, 2 failed; the committed tests with that file excluded, started 03:01:39, 12
files, 156 passed. Logs: `.tools/m6g-review-tests.log`, `.tools/m6g-suite-committed.log`, and the
review's `.tools/vm6e-*`.

1. Should-fix: the alarm's three failed reports were not always a minute apart. After a failed
   report the alarm was planned for the sooner of a minute later and the stops that need no report
   (3 h, the 10-minute rule, a drain's 30 minutes), at their times when the alarm was set. If that
   stop was put off before the alarm ran (a Join puts off the 10-minute rule; by reading the code,
   00:00 UTC could cancel a planned 3 h stop), the alarm still read a report, which counted, a
   second after the failed one. The review's test 1 read at T0 + 604, 605 and 665 s, and the third
   read stopped the engine as `reports_failed` under a show made at T0 + 604.5 s (`201`, then
   `404`). Rare: the 10-minute rule falls due while the engine runs only if the engine wrongly
   reports a show (D23). The review's suggestion: at an alarm less than a minute after a failed
   read, decide the stops that need no report without reading a report, and set the alarm for the
   minute.
2. Should-fix: the day's refusal could say 00:00 UTC when it ended at the next report. Until the
   alarm's next report gives a show's end, the object counts a show the engine has already ended as
   running. A visitor near their 30 minutes who ended a show and tapped Play again before that
   report was told 00:00 UTC (the review's test 2: `Retry-After` 57560 at 29 min 46 s of true time,
   30 min 6 s counted), and a Join after the report got `201`. Normal play, at the end of a
   visitor's daily allowance. The review's suggestion: while one of the visitor's counted shows is
   still open, answer as when uncounted Joins tip the count, the sooner of 00:00 UTC and a minute.
3. Minor: two branches of the fourth round's `Retry-After` rule had no test that failed without
   them: the hour's "or sooner if a counted show leaves the hour first", and the day's cap at 00:00
   UTC when uncounted Joins tip the count (with each removed alone, all 156 tests passed). Both
   were correct by reading.
4. Minor: `ARCHITECTURE.md` Sections 9 and 10 described the limits' inexact cases for the hour
   only. The day's count is also stricter in two short-lived cases: in the counted-twice corner the
   show's time counts twice until the Join's `201` is read, and a show the engine has ended counts
   as running until the next report (the cause of item 2).

Reproduced on 6bd0d2e, whose `worker/src` is 763f98d's (all times +08:00, on this machine; logs
`.tools/cu1-*`): at 17:26:52, before any change, the review's file alone, 2 tests, 2 failed with
its values (test 1: reports asked at T0 + 604, 605 and 665 s, then `404` and `reports_failed`;
test 2: `Retry-After` 57560 and `reopensAt` 00:00 UTC at T0 + 40 s). Items 3 and 4 on 6bd0d2e's
committed files, after the fix was written but outside the tree: from 17:47:57, its 156 committed
tests in a scratch copy of its `worker/` (`.tools/cu1-head-removals.mjs`) passed as they are, with
the hour's sooner end removed alone and with the day's cap at 00:00 UTC removed alone; and `git
show 6bd0d2e:ARCHITECTURE.md` describes the counted-twice corner for the hour only ("stricter by
one, never looser"), while Section 10's row names the day's two cases as "not yet described in
Section 9".

Fixed:

1. `worker/src/engine-host.ts`, `tick`: an alarm that runs less than a minute after the alarm's last
   failed report reads no report, whatever set it (a stop that needs no report, a request or a
   retry): it decides those stops alone (`decideStop` with no report: 3 h, the 10-minute rule, a
   drain's 30 minutes) and stops the engine under that rule if one is due. The failure's time is
   stored with the count (`failed_report_at_ms`) and cleared by a good report. `nextAlarmAt`
   (`host-rules.ts`) plans the next read a minute after the failed one, not a minute after an
   alarm that read none (`failedReportAtMs`), so the alarm's reads stay a minute apart whatever
   runs in between. The review's suggestion, as it stands.
2. `worker/src/engine-host.ts`, `visitorLimit`, and `host-store.ts`: whether the day refuses still
   rests on the show time counted up to now (an open show counted as running), and only the time
   it gives changed. It is 00:00 UTC once the show time that no report can take back uses up the
   30 minutes (`visitorKnownShowMsToday`): the shows that ended, and each show still open up to
   `seen_ms`, the latest moment the object knows it ran, its `201`'s arrival or the asking of a
   report that listed it running (the engine answered that report later, so whatever end a later
   report gives the show is no earlier). Else a minute at most (00:00 UTC if sooner), as when Joins
   not counted yet tip the count. A report used to mark a listed show seen when its answer came; it
   is now when it was asked for, and never earlier than already stored, since the alarm's report and
   a stats refresh can be answered out of order. Not the review's suggestion as it stands: with a
   minute whenever a counted show is open, a visitor whose known time already uses up the day, and
   who is still playing, would be told a minute, again and again, until the show ends. (Added after
   M6's sixth review: "the shows that ended" were not all known in full, and "whatever end a later
   report gives the show is no earlier" held only for a show seen running: an ended show's end comes
   from the answer's arrival, and a report whose answer came back sooner moves it earlier; a show
   first learned from the ended list was marked seen at that answer's arrival, after its end, which
   counted once a stale report re-opened it. See "Sixth review of M6", item 1, fixed since.)
3. Tests for the two branches (below), each failing with its branch removed.
4. `ARCHITECTURE.md` Section 9 ("Joins whose answer was lost") describes the day's two stricter
   cases, and Section 10's row names them.

`ARCHITECTURE.md` says what changed and why: Section 5, As built in M6 (the day's refusal); Section
9 (item 3, an alarm less than a minute after a failed report reads none; the day's two stricter
cases; the refusals' `Retry-After`, from the known time); Section 10's visitor limits; Section 12
(the Worker tests). The comments of `HOST.failedReportsStop` (`settings.ts`) and of `decideStop` and
`nextAlarmAt` (`host-rules.ts`) say so too.

The tests: the review's two, kept as written and now committed; in `host-rules.test.ts`, "after a
failed report, plans the next read a minute after the failure, from an alarm that read none"; in
`engine-host.test.ts`, under "the alarm's reads after a failed report and the day's refusal (M6's
fifth review)", 7 new ones: an alarm planned for the 3 h stop, which 00:00 UTC cancels, reading no
report (reads at 23:59:50, 00:00:50 and 00:01:50 UTC, the outage taking the first two, and the
engine still running); an alarm sooner than a minute after a failed report making the 10-minute
stop on time without a read (one read, at T0 + 604 s; `no_show_requests` at T0 + 605 s); the day's
refusal for a show the last report saw running (`Retry-After` 60 and `reopensAt` a minute away
before that report, 00:00 UTC after it, with 30 min 30 s known); a show's known time kept at its
latest when two reports' answers arrive out of order (a `HostStore` test: 60 s known, 66 s
counted); a show known to run until its report was asked for, not answered (`Retry-After` 60,
where a show seen when the answer came would give 00:00 UTC, then a `201` once the next report
gives the show's end); and the two branches: the hour's `Retry-After` 10 when the oldest counted
show leaves the hour 10 s after a refusal that a lost Join tipped, then a `201`; the day's
`Retry-After` 20 and `reopensAt` 00:00 UTC for one 20 s before midnight, then a `201` at 00:00 UTC.

Before and after, on 2026-12-06 (all times +08:00; logs `.tools/cu1-*`):

- On 6bd0d2e's `worker/src`, in a scratch copy with the working tree's tests
  (`.tools/cu1-old-src.mjs`, 17:37:34; the tree was not touched), 8 of the 166 failed: the
  review's 2, with its values; the new `host-rules` test (the next alarm at T0 + 60 s where
  T0 + 10 s); and 5 in `engine-host`, with the old code's values: reads at 23:59:50, 00:00:20 and
  00:01:20 UTC where 23:59:50, 00:00:50 and 00:01:50, and the engine stopped as `reports_failed`
  with B's poll `404`; reads at T0 + 604 and 605 s where 604 only; `Retry-After` 57560 and 00:00
  UTC before the report where 60 and a minute away; 57525 and 00:00 UTC for a show known to run
  until its report was asked for, where 60; and the store test, with no known time to read ("is
  not a function"). The 2 tests of the two branches pass there: they test what 6bd0d2e already
  does.
- Each part of the fix, and each of the two branches, removed alone in a scratch copy of the fixed
  code (`.tools/cu1-mutate.mjs`, 10 removals, 17:38:14 to 17:38:40): with none removed, 166 passed;
  each removal failed at least the test written for it. An alarm sooner than a minute after a
  failed report reading a report again: 3 (the review's test 1, the 3 h and the 10-minute tests);
  such an alarm deciding no stop: 1 (the 10-minute test); the next read a minute after the alarm
  that read none: 2 (the 3 h test and the plan test); no failure time stored: 3; the day's 00:00
  UTC from the counted time again: 3 (the review's test 2, the last-report test and the asked-for
  test); an open show adding no known time (the review's suggestion, in effect: a minute whenever
  an open show's time tips the count): 4 (two earlier day tests, the last-report test and the store
  test); a show seen when its report's answer came: 2 (the store test and the asked-for test); seen
  without the `MAX`: 1 (the store test); the hour's sooner end removed: 1; the day's cap at 00:00
  UTC removed: 1.

All of M6's "Done when" checks again, on the fixed code (2026-12-06). `worker/src` ran in them as
it is committed with this round; the engine did not change:

- `npm test -- --reporter=default` from PowerShell, started 17:40:51.522: 13 test files, 166 tests
  passed, Vitest's duration 2.31 s; then `npm run typecheck` (17:40:54): exit 0. The CPU lines (Node
  v26.3.1, win32 x64): the dearest mean `POST /shows`, 0.405 ms CPU and 0.311 ms wall; the slowest
  single run 13.5 ms of wall time (an alarm), and the first request of the process 24.1 ms. The
  test files, typechecked with the third round's scratch config, gave the same 7 errors of Node's
  and Workers' types as in the fourth round's re-run (17:41:04), none in this round's code.
- `node --test "scripts/tests/*.test.mjs"` (17:41:09): 25 tests, 25 passed.
- `npx wrangler dev --help` (17:41:13): no option mentions containers or Docker.
- 8787, 18080, 8081, 8090 and 8080 did not answer (17:41:23, Node `fetch`). The dev engine on 18080,
  from a `.cmd` file under `.tools/` (started 17:41:31): "Tomcat started on ports 18080 (http), 8090
  (http)", "Tomcat started on port 8081 (http)", "Started EngineApplication in 3.542 seconds";
  readiness `UP` at 17:41:49.657.
- `node scripts/make-headers.mjs --dev --out worker/dev-assets/_headers` (17:41:52), then
  `WRANGLER_SEND_METRICS=false npx wrangler dev -c wrangler.dev.jsonc --var
  ENGINE_URL:http://localhost:18080 --persist-to <a new folder under .tools/>`: "Ready on
  http://127.0.0.1:8787" at 17:42:00, with the same bindings as in M6.
- The reach script (17:42:04): `GET /api/v1/status` `200` with `engine: "asleep"`; `POST
  /api/v1/wake` `200 {"engine":"ready","prewake":true}`; `GET /api/v1/engine/stats` `200` with the
  engine report's stats; a foreign `Origin` `403 forbidden_origin` on `/wake` and on `/shows`; `GET
  /api/v1/test/crowds` `404`; `OPTIONS /api/v1/shows` `405` with `Allow: POST`.
- `node scripts/play.mjs http://localhost:8787 --report http://localhost:8081 --secrets <file>`,
  17:44:14.437 to 17:44:39.357: exit 0; `POST /shows -> 201 in 101 ms`; the first payment staged
  (`202`), the retry `201` with the ticket, `chargeCount 1`, `recoveredFromTimeout true`, `settledBy
  "retry"`; result `sold_out`, 432 of 432 sold, `secondTicketsRefused 0`, `chargedTwice 0`,
  `checkComplete true`, `durationWallMs` 18672; all 10 checks "ok".
- `node scripts/headers.mjs http://localhost:8787/` (17:44:43): `200` with the dev build's CSP, exit
  0. On `/api/v1/status`: `cache-control: no-store`, `x-content-type-options: nosniff` and
  `cross-origin-resource-policy: same-origin`, and no CSP (exit 1, as written).
- `WRANGLER_SEND_METRICS=false npx wrangler deploy --dry-run` (17:44:52 to 17:44:58): as it is, exit
  1, `game/dist` does not exist; with a temporary stand-in `game/dist` (the dev page and the
  production `_headers`), exit 1, "The Docker CLI is needed to build the configured image before
  deploying (even in dry-run mode)"; a temporary copy of the config without its `containers` block,
  exit 0: "Total Upload: 69.48 KiB / gzip: 19.28 KiB" (66.83 KiB in the review's run; this round's
  code), the bindings listed, "--dry-run: exiting now." The stand-in and the copy were then deleted.
- The object's own lines in `wrangler dev`'s output: "waking the engine (early wake)", "the engine
  is ready, 10 ms after the start call", then "stopping the engine: the wake started no show in 2
  minutes" and "the engine has stopped (exited, stopped: the wake started no show in 2 minutes),
  awake 104 s": the play run came 2 min 10 s after the reach script's early wake, and the dev
  engine, running since 17:41:49, reports its idle time from its own start, not the wake's (as
  "Found in M6" says of `showRanSinceStart`). Then "waking the engine (for a show)", "the engine is
  ready, 6 ms after the start call", "a show ended (0 running)", "stopping the engine: no show for 5
  minutes" and "the engine has stopped (exited, stopped: no show for 5 minutes), awake 322 s" (seen
  17:49:36.667), with no request after the headers check. Its SQLite, read read-only at 17:45:43 and
  again after the stop (17:49:44): the early wake from 17:42:04.541 (ready 10 ms later, `show_ran`
  0) to 17:43:48.819, `idle_no_show`, "exited"; the show's wake from 17:44:14.527 (ready 6 ms later,
  `show_ran` 1) to 17:49:36.327, `idle`, "exited", last seen by the alarm that stopped it at
  17:49:36.323, 5 min 0.006 s after the visitor's show ended by its row; and the one visitor show,
  from 17:44:14.603 (the `201`'s arrival) to 17:44:36.317, 3 ms after the engine logged its end
  (17:44:36.314).
- `node scripts/check-log.mjs` with the object's own visitor hash (read from its SQLite) and with
  `play.mjs`'s secrets, on the complete logs (17:50:30): `wrangler dev`'s output (76 lines searched)
  and the dev engine's log (147 lines, ending with Maven's lines about the stop), none of the 8
  values. A scratch copy of the engine log with the hash appended gave "FOUND the visitor hash" (the
  copy was then deleted). As before, `wrangler dev`'s output had its own lines per request (35) and
  banner lines with `127.0.0.1:8787` (13), and the engine's log the designed once-per-start line and
  the embedded PostgreSQL's two loopback listen lines.
- Stopped by the process ids started (each recorded while it ran): at 17:50:02.290 the wrangler
  process of `wrangler dev` (the rest of its tree had exited 3 s later); at 17:50:05.331 the dev
  engine's JVM, after which its Maven JVM and `cmd` exited (Maven: "Process terminated with exit
  code: -1"); then its PostgreSQL, `pg_ctl -D <its data folder> -m fast stop` at 17:50:15 ("server
  stopped"). At 17:50:17 none of those ids was alive and no process named the run's folders; at
  17:50:20 nothing answered on 8787, 18080, 8081, 8090 or 8080 (Node `fetch`). The two folders this
  run's `wrangler dev` made under `.wrangler/tmp`, and its PostgreSQL's data folder, were removed.

### Sixth review of M6 (2026-12-07): passed, with M4's changes; its two problems reproduced, then fixed

An independent review of the clean-up round of 2026-12-06 (6bd0d2e to c15e4b9: 308015a closed
M6's fifth review, cece27b and c15e4b9 M4's third) re-ran every "Done when" check of M6 and M4 on
c15e4b9 and passed both milestones. It reported, all as recorded here: the engine's clean verify,
256 tests and 1 integration test, 0 failures; 166 Vitest tests; `play.mjs` ok; the idle stop
300.012 s after the show's end; the log check, none of the 8 values; the dry run, 69.48 KiB. The
round's claims held: 8 of the 166 tests fail on 6bd0d2e's `worker/src`, and each of M6's 10
removals and M4's 11 breaks fails its tests, as did 4 breaks of the reviewer's own. No must-fix;
one should-fix (M6, the Worker's store) and one minor (in M4's changes), both fixed here in one
round, which the 5-hour usage limit stopped on 2026-12-07 at about 02:12 and which went on on
2026-12-09. Its tests, `worker/test/ReviewKnownTimeFromArrival.test.ts`, are committed as written.
The review's logs and scratch files are under `.tools/` (`vcu1-*`); this round's are `.tools/cu2-*`.

1. Should-fix: two times on `applyReportedShows`' ended path came from the answer's arrival
   (`now`), where the fifth review's fix 2 needs the asking. (a) An ended show's end is
   `now - endedForMs`, late by the time the answer took to arrive; a later report whose answer came
   back sooner moved it earlier, and as an ended show counted in full as known, that took back
   known show time. (b) A show first learned from the ended list (a lost Join's show) was stored as
   seen at that answer's arrival, after its end; a stats refresh asked before the end and read after
   the alarm's report re-opened it (`ended_ms` NULL, `seen_ms` kept at the `MAX`), and it then
   counted as known to run until that arrival. In both a visitor whose true show time today is
   under 30 minutes was told `Retry-After` of about 57,500 s and `reopensAt` 00:00 UTC, and the next
   report let them through. The review's tests: a slow answer (29 min 56 s true, 30 min 0.5 s
   "known": `Retry-After` 57530, then `201` at T0 + 130 s); a lost Join's show re-opened (29 min
   57.2 s true, 30 min 2 s "known": 57535, then `201` at T0 + 125 s); and two store tests (known
   60500 ms, then 56000 ms; 60000 ms, then 55200 ms). It made untrue, in this corner, this file's
   Status entry of 2026-12-06 and the fifth review's fix 2, `ARCHITECTURE.md` Section 9 ("whatever
   end a later report gives the show is no earlier") and the Javadoc of `visitorKnownShowMsToday`.
   An answer's time bounds it (the management port's 5 s at most), so it is rare. Rated should-fix,
   as the fifth review rated that symptom; must-fix if a claim untrue in a corner counts as a false
   claim here.
2. Minor: the look sentences that M4's third review rewrote left out two things that make the
   conductor look sooner. `ARCHITECTURE.md` 6.1 ("It looks when the gate's next token or the next
   arrival is due, and otherwise 50 ms of show time after the last look began") and the Javadoc of
   `LiveShow.TICK_MS` ("or sooner if the gate's next token or the next arrival is due"): its wait
   also ends at once when a crowd buyer waits to be placed (`joinsWaiting`; 6.1's "HTTP buyers"
   says a join wakes the conductor at once), and when an end is asked for (the show then ends with
   no further look). No guarantee rests on them.

Reproduced on c15e4b9 (times +08:00; logs `.tools/cu2-*`). Item 1: on 2026-12-07 at 02:05:59, the
review's file alone, 4 tests, 4 failed with its values (`Retry-After` 57530 and 57535 with
`reopensAt` 2026-12-05T00:00:00.000Z; known 60500 then 56000 ms, and 60000 then 55200 ms). Item 2,
by reading c15e4b9: the Javadoc (`LiveShow.java`, lines 244 to 251) and 6.1 (lines 589 to 591)
against the wait (lines 1505 and 1506: `awaitShowTime(nextLook(now), () -> this.ending ||
this.endRequested != null || this.joinsWaiting)`), `ShowClock.awaitShowTime`, which looks at its
stop before it waits, and the loop, which ends when an end cut the wait. The Javadoc of
`endRequested` and 6.1's "Ending early" (M5) said the conductor ends the show "at its next look",
untrue for the same reason.

The same flaw was looked for wherever the object treats a time as known, and in every read that a
later read can move. Three more cases, each reproduced by a new test (below):

- An end that no later report should move was moved earlier. A show that a report no longer listed
  ended then (as when the engine lists no ended shows, or its 10 minutes of them have passed), but
  a report answered before that one and read after it listed the show as ended earlier: known and
  counted 659 s, then 60.5 s. With an engine that lists no ended shows, such a stale report listing
  the show running re-opened it with less known time than before (116.5 s, then 115 s).
- In development the engine runs on through a stop the object believes in, so the next wake's
  report listed a show that the stop had ended, with its earlier end: a visitor told 00:00 UTC then
  got `201` (the show's end moved from T0 + 180 s to T0 + 30 s).
- Not in c15e4b9 but in this round's first fix: with an ended show known only from the asking, its
  known time stays short of its counted end by the round trip of the report that gave the end, so a
  visitor whose count passes 30 minutes by less than that would be told a minute at each try, until
  00:00 UTC.

No other: a show's start (the `201`'s arrival, or a report's arrival less its running time) is
never moved by a later report; the stats copy's times are shown, not counted; the hour's
`Retry-After` comes from the counted starts; and the copy's projected idle stop and a failed
report's time err late, which only puts a stop or the next read off.

Fixed:

1. `worker/src/host-store.ts`, `applyReportedShows` and `endRunningShows`: `seen_ms`, up to when a
   show's time is known, comes from the asking of reports only. A show listed running ran until the
   report was asked for (as since the fifth review); one listed as ended ran until that asking less
   `endedForMs` (it ended no sooner), a show first learned from the ended list too.
   `visitorKnownShowMsToday` counts every show up to `seen_ms`, an ended one included. No end is
   written earlier than `seen_ms` (`MAX(started_ms, seen_ms, ...)`): a later report whose answer
   came back sooner still moves an end earlier, but takes back no known time. An end that no later
   report can move is final (`seen_ms` is the end): a show still open that a report no longer lists;
   an ended show that a report asked after its end no longer lists, when the engine lists ended
   shows (it lists each for 10 minutes after its end; a report asked before that end says nothing
   of it); and every show at its container's exit (no report of that container is read after it,
   and in development the next wake's report writes no end below `seen_ms`, though it re-opens a
   show the development engine still runs, which is right, as the show ran on; M6's seventh
   review, item 2). The review's candidate (a show
   listed as ended known until the asking less `endedForMs`, at the `MAX`, and ends no report can
   move counted in full) is the first part; the final ends of ended shows close the third case
   above, which it would leave until 00:00 UTC: in that corner a retry is now told a minute until
   the show's end is final, about 10 minutes after it while the engine runs, or at the container's
   exit (the idle stop comes 5 minutes after the last show if no other runs). `countShow`'s Javadoc
   no longer says that a replay is not counted (it is, since M6's third review).
2. `LiveShow`, the Javadoc of `TICK_MS` (a crowd buyer waiting to be placed brings the look at
   once; an end asked for cuts the wait, and the show ends with no further look) and of
   `endRequested` (the show ends as soon as the conductor sees it: at once if it was waiting, for
   the doors or the next look, or else when the look under way is done); `ARCHITECTURE.md` 6.1, the
   conductor's look and M5's "Ending early", which also counted the quiet rule among the ends set
   under the show's lock (the conductor finds a quiet page at a look). Javadoc only: the engine's
   code did not change.
3. The sentences: this file's Status entry of 2026-12-06 and the fifth review's fix 2 (marked), the
   third review of M4's fix 1 (marked: its "Each sentence now says what the code does" did not hold
   for these two), `ARCHITECTURE.md` Sections 5, 9, 10 and 12, the Javadoc of
   `visitorKnownShowMsToday`, `applyReportedShows`, `endRunningShows` and `countShow`, and of
   `visitorLimit` (`engine-host.ts`), and "Found in M6"'s note for M10.

`ARCHITECTURE.md` says what changed and why: Section 9 (a show's end, late by the answer's time,
moved by a sooner answer but never below the known time; the final ends; the day's stricter case of
a stale report; the day's `Retry-After` from the asking, and its minute corner), Section 5 (As built
in M6), Section 10's visitor limits and Section 12 (the Worker tests). D25 stays: the count is the
same but in these corners, where an end is no longer moved below the known time (stricter, never
looser); what changed is what the object treats as known, which decides the refusal's time.

The tests: the review's four, kept as written and now committed; in `engine-host.test.ts`, under
"the day's known show time from the askings of reports, never an answer's arrival (M6's sixth
review)", 7 new ones: an ended show known to run until the asking less the time since its end, then
pinned by the next report (a report asked at T0 + 64 s that reached the engine at T0 + 66 s, 6 s
after the show's end: `Retry-After` 60 and `reopensAt` a minute away at 30 min 1 s counted and 29
min 59 s known, then 00:00 UTC after the next report); a show its container's exit ended, counted
in full (00:00 UTC at the crash, 30 min 3 s counted where the reports alone knew 29 min 57 s, and
again after another container's first report); an ended show's end made final by the exit (a
report answered at once and read 2 s later: a minute before the crash, 00:00 UTC after); the end a
stop gave a show kept in development against the next wake's report (00:00 UTC before and after;
the end T0 + 180 s); and three `HostStore` tests: a final end kept against a stale ended listing
(659 s known and counted, before and after), the known time of a final end kept when a stale
running listing re-opens the show (116.5 s, 116.5 s, then 176 s at the next report), and an ended
show's end made final by a report asked after it that no longer lists the show, not by one asked
before (56 s known and 58 s counted, the same after the stale report, then 58 s and 58 s).

Before and after, on 2026-12-09 (all times +08:00; logs `.tools/cu2-*`):

- On c15e4b9's `worker/src`, in a scratch copy with the working tree's tests
  (`.tools/cu2-old-src.mjs`, 12:20:09, and again at 12:46:02 with the tests as committed, the same
  result; the tree was not touched), 10 of the 177 failed: the
  review's 4, with its values, and 6 of the 7 new ones, with the old code's values: `Retry-After`
  57530 and 00:00 UTC where 60 and a minute away (the pinned end, and the exit's end of an ended
  show); `201` where 00:00 UTC, and the show's end at T0 + 30 s where T0 + 180 s; 60.5 s known and
  counted where 659 s; 115 s re-opened where 116.5 s; and 58 s known where 56 s, before and after
  the stale report. The exit's end of an open show passes there: c15e4b9 counted every ended show
  in full.
- Each part of the fix removed alone in a scratch copy of the fixed code (`.tools/cu2-mutate.mjs`,
  9 removals, started from 12:19:37 to 12:20:00, and again from 12:45:41 to 12:45:59 on the code
  and tests as committed, the same counts): with none removed, 177 passed; each removal
  failed at least the test written for it. A show first learned from the ended list seen at the
  answer's arrival: 2 (the review's lost-Join tests); an ended listing raising no known time: 3; an
  ended show known in full again: 5; a show no report lists any more, its end not final: 2; the
  exit making no end final: 3; the exit making final only the shows it ends: 1; an ended show the
  engine no longer lists, its end not final: 1; any report that does not list an ended show making
  its end final, even one asked before that end: 1; ends allowed below `seen_ms`: 2.

All of M6's "Done when" checks again, on the fixed code (2026-12-09). `worker/src` ran in them as
this round commits it; the engine changed in its Javadoc only, and its clean verify ran too:

- `npm test -- --reporter=default` from PowerShell, started 12:26:02.751: 14 test files, 177 tests
  passed, Vitest's duration 2.05 s; then `npm run typecheck` (12:26:05): exit 0. The CPU lines (Node
  v26.3.1, win32 x64): the dearest means `POST holds`, 0.328 ms CPU, and `POST /shows`, 0.284 ms
  wall; the slowest single run 13.0 ms of wall time (an alarm), and the first request of the process
  28.2 ms. The test files, typechecked with a scratch config like the third round's (12:26:20),
  gave the same 7 errors of Node's and Workers' types as in the last round's re-run, none in this
  round's code or in the review's test file.
- `.\mvnw.cmd -B clean verify` after `. .\scripts\env.ps1`, 12:26:45.158 to 12:32:08.308: BUILD
  SUCCESS, 256 tests and 1 integration test, 0 failures (Maven's total 05:20 min); no "terminating
  connection" line, and at 12:32:35 no process named its PostgreSQL's data folder. Log
  `.tools/cu2-verify-1.log`. As in M4's checks: the shuffle (master seed 20261204) chi-squared
  367.63 with 360 degrees of freedom, p = 0.3793; 600 admissions in place order; the fast-forward's
  360 admissions the same at both speeds, the last at 32,917 ms. The seeded show (seed 81273):
  `sold_out`, sold 432 of 432; `secondTicketsRefused`, `seatLedgerMismatches`, `chargedTwice`,
  `chargesWithoutTicketOrRefund`, `ticketsWithoutOneCharge` and `outOfOrderAdmissions` 0;
  `checkComplete` true; 36,183 ms from creating the show to the checked result, peak heap in use
  179 MiB. The concurrency test's five seeds: captured payments equal tickets (89, 93, 80, 87 and
  85). The model test: the paying run's master seed 8659447615436717085 (300 sequences, every step
  matched), the seat-only run's 213787226591108657 (1,000 sequences, 30,000 steps).
- `node --test "scripts/tests/*.test.mjs"` (12:26:27): 25 tests, 25 passed.
- `npx wrangler dev --help` (12:26:31): no option mentions containers or Docker.
- 8787, 18080, 8081, 8090 and 8080 did not answer (12:25:57, Node `fetch`). The dev engine on 18080,
  from a `.cmd` file under `.tools/` (started 12:32:45): "Tomcat started on ports 18080 (http), 8090
  (http)", "Tomcat started on port 8081 (http)", "Started EngineApplication in 1.669 seconds";
  readiness `UP` at 12:32:58.215.
- `node scripts/make-headers.mjs --dev --out worker/dev-assets/_headers` (12:33:09), then
  `WRANGLER_SEND_METRICS=false npx wrangler dev -c wrangler.dev.jsonc --var
  ENGINE_URL:http://localhost:18080 --persist-to <a new folder under .tools/>` (started 12:33:14):
  "Ready on http://127.0.0.1:8787", with the same bindings as in M6; `/api/v1/status` answered `200`
  at 12:33:18.756.
- The reach script (12:33:24): `GET /api/v1/status` `200` with `engine: "asleep"`; `POST
  /api/v1/wake` `200 {"engine":"ready","prewake":true}`; `GET /api/v1/engine/stats` `200` with the
  engine report's stats; a foreign `Origin` `403 forbidden_origin` on `/wake` and on `/shows`; `GET
  /api/v1/test/crowds` `404`; `OPTIONS /api/v1/shows` `405` with `Allow: POST`.
- `node scripts/play.mjs http://localhost:8787 --report http://localhost:8081 --secrets <file>`,
  12:33:33.309 to 12:34:16.791: exit 0; `POST /shows -> 201 in 73 ms`; the first payment staged
  (`202`), the retry `201` with the ticket, `chargeCount 1`, `recoveredFromTimeout true`, `settledBy
  "retry"`; result `sold_out`, 432 of 432 sold, `secondTicketsRefused 0`, `chargedTwice 0`,
  `checkComplete true`, `durationWallMs` 37958; all 10 checks "ok".
- `node scripts/headers.mjs http://localhost:8787/` (12:34:24): `200` with the dev build's CSP, exit
  0. On `/api/v1/status`: `cache-control: no-store`, `x-content-type-options: nosniff` and
  `cross-origin-resource-policy: same-origin`, and no CSP (exit 1, as written).
- `WRANGLER_SEND_METRICS=false npx wrangler deploy --dry-run` (12:34:49 to 12:34:54): as it is, exit
  1, `game/dist` does not exist; with a temporary stand-in `game/dist` (the dev page and the
  production `_headers`), exit 1, "The Docker CLI is needed to build the configured image before
  deploying (even in dry-run mode)"; a temporary copy of the config without its `containers` block,
  exit 0: "Total Upload: 72.95 KiB / gzip: 20.36 KiB" (69.48 KiB in the review's run; this round's
  code), "--dry-run: exiting now." The stand-in and the copy were then deleted.
- The object's own lines in `wrangler dev`'s output: "waking the engine (early wake)", "the engine
  is ready, 10 ms after the start call", "a show ended (0 running)", "stopping the engine: no show
  for 5 minutes" and "the engine has stopped (exited, stopped: no show for 5 minutes), awake 350 s"
  (seen 12:39:14.511), with no request after the headers check. The play run's show started 8.633 s
  after the reach script's early wake, so it ran in that wake. Its SQLite, read read-only at
  12:34:30 and again after the stop (12:39:27): the one wake, from 12:33:24.812 (ready 10 ms later,
  `show_ran` 1) to 12:39:14.457, `idle`, "exited", last seen by the alarm that stopped it at
  12:39:14.453, 5 min 0.013 s after the visitor's show ended by its row; and the one visitor show,
  from 12:33:33.445 (the `201`'s arrival) to 12:34:14.440. At the first read its end was
  12:34:14.441 and it was known to run until 12:34:14.437, 4 ms short of that end (the round trip
  of the report that gave it); a later report whose answer came back sooner moved the end to
  12:34:14.440, 1 ms after the engine logged it (12:34:14.439), and the container's exit made that
  end final (known until 12:34:14.440), as Section 9 now says.
- `node scripts/check-log.mjs` with the object's own visitor hash (read from its SQLite) and with
  `play.mjs`'s secrets, on the complete logs (12:40:07): `wrangler dev`'s output (91 lines searched)
  and the dev engine's log (147 lines, ending with Maven's lines about the stop), none of the 8
  values. A scratch copy of the engine log with the hash appended gave "FOUND the visitor hash" (the
  copy was then deleted). As before, `wrangler dev`'s output had its own lines per request (54) and
  banner lines with `127.0.0.1:8787` (13), and the engine's log the designed once-per-start line and
  the embedded PostgreSQL's two loopback listen lines.
- Stopped by the process ids started (each recorded while it ran): at 12:39:43.036 the wrangler
  process of `wrangler dev`; at 12:39:46.065 the dev engine's JVM, after which its Maven JVM and
  `cmd` exited (Maven: "Process terminated with exit code: -1"; `cmd` at 12:39:46.109); then its
  PostgreSQL, `pg_ctl -D <its data folder> -m fast stop` at 12:39:49 ("server stopped"). At
  12:39:51 none of the recorded ids (the dev engine's tree, its PostgreSQL and `wrangler dev`'s
  tree) was alive and no process named the run's folders; at 12:39:55 nothing answered on 8787,
  18080, 8081, 8090 or 8080 (Node `fetch`). The two folders this run's `wrangler dev` made under
  `.wrangler/tmp`, and its PostgreSQL's data folder, were removed (12:42:52).

### Seventh review of M6 (2026-12-09): passed; three minor problems in the text, closed the same day

An independent review of the sixth review's fixes only (c15e4b9 to ac880d4; the rounds before were
reviewed already) re-ran M6's "Done when" checks on ac880d4 and passed M6. Its numbers: 177 Vitest
tests and the typecheck (12:56:22), the 25 node tests; through `wrangler dev`, with the dev engine
on 18080, `play.mjs` played a whole show (12:58:10 to 12:58:39, exit 0, 432 of 432 sold, 10 checks
`ok`); the idle stop came 5 min 0.019 s after the show's end, which the container's exit made
final; the dry run without the `containers` block gave 72.95 KiB; the log check found none of the
8 values. The engine's change is Javadoc only, which it checked against the code, so the clean
verify was not run again (the sixth round's, 12:26:45 to 12:32:08: 256 tests and 1 integration
test, 0 failures). The round's claims reproduced exactly: on c15e4b9's `worker/src`, 10 of the 177
tests fail with the values recorded above, and each of the 9 removals fails its tests. A random
search of 30,000 production and 30,000 development scenarios (report answers late, stale or
reordered; Joins, some answers lost; container exits; a development engine running on through a
stop) found no broken rule on ac880d4: the known time never goes down or above the counted time,
no end falls before the engine's, an end is late by one round trip at most, and every end is final
after an exit. The same search fails at once on c15e4b9 ("known went down"). The "a minute" corner
keeps Section 9's rule: each such `Retry-After` was a true lower bound, and the end became final
610 to 640 s after it. No must-fix, no should-fix, and no Review test, since none of its problems
is in the code. It reported three minor problems, left open at first, as that session's last fix
round was used, and closed the same day, before M7's first push (below). The 5-hour usage limit
stopped the review once
(13:27 to 14:39). Its logs and scratch files are under `.tools/` (`vcu2-*`, `vcu2-fuzz/`).

1. Minor, closed: `ARCHITECTURE.md` Section 9's sentences on the day's stricter cases (a show the
   engine has ended counts as running until the next report; a stale report re-opens an ended show
   until the next one) and Section 10's "Visitor limits" row leave out the container's exit. If the
   container exits before that next report, the exit ends the show there, and that end is final, so
   the visitor is refused until 00:00 UTC with up to about a minute of their 30 minutes left (the
   review's scratch probes P3 and P5: `Retry-After` 57500 and 57480, with 29 min 26 s and 29 min
   31 s of true show time). The count is stricter, never looser, and the code follows Section 9's
   rule that the exit's end counts in full; the gap predates the sixth round (the probes behave the
   same on c15e4b9). To close it, name the exit case in both places, or, in the code, keep a
   re-opened show's earlier end at the exit; which one is the owner's choice. Closed on 2026-12-09
   in the docs, the owner's choice: Section 9 and the row now name the exit case.
2. Minor, closed: "Sixth review of M6", item 1, says that in development the next wake's report "then
   moves no end". When the development engine still runs a show that the stop ended, that report
   re-opens it (probe P4), which is right, since the show ran on. `endRunningShows`' Javadoc says it
   precisely ("no end below `seen_ms`"); `applyReportedShows`' Javadoc ("does not move it") is as
   loose as that sentence. Closed on 2026-12-09: both now say that this report writes no end below
   `seen_ms` and re-opens a show the development engine still runs.
3. Minor, closed: in `worker/test/engine-host.test.ts`, the comment of the test "counts an ended
   show's end in full once its container exits" says that before the fix a retry got "a minute
   again, at each try for the rest of the day". On c15e4b9 the first try already got 00:00 UTC
   (`Retry-After` 57530): the comment describes the first version of the sixth round's fix. Closed
   on 2026-12-09: the comment now says so.

### Found in M6, for later sessions

- `wrangler dev` (workerd) evicts an idle Durable Object. After the first play run, the alarm 38 s
  after the last request (the headers check's `GET /api/v1/status`, 20:39:59.761) met a new
  instance, and the dev transport's belief that the engine ran, kept in memory, was gone: the alarm
  closed the wake as "found stopped" after 120 s, though the dev engine still ran, so the idle stop
  from its report never came. The belief is now kept in the object's SQLite (`RunningFlag`, key
  `dev_engine_running`), as Section 9 expects `ctx.container.running` to outlive an eviction.
  `engine-host.test.ts` restarts the object between a wake and the next alarm; on the old wiring it
  fails ("expected 'asleep' to be 'ready'", checked by putting the old line back, then restoring
  it).
- That belief then outlived a stopped `wrangler dev`: the repeat of the reach script at 20:49:15
  woke the engine, the session was stopped half a minute later, and the open wake stayed in
  `.wrangler/state`. The next session would have believed the engine awake since then and counted
  the gap as awake time, up to the dev budget. The flag now counts only while the open wake was
  seen within the inactivity timeout (5 min; every alarm, each minute while awake, marks it), so
  such a wake ends as "found stopped" at its last sight plus 5 min, as production settles a
  container that went. The new test ("does not believe it after a stopped session") failed on the
  old rule at 21:02:19 (`usedTodayMs` 10800000 and `boxOffice` "closed" where 330000 and "open"
  were expected) and passes on the new one; the 21:03 check above ran on the real state.
- In development the "wake" only changes the object's belief, so `typicalWakeMs` there measures
  nothing (its wakes took 7 to 23 ms), and the engine's `showRanSinceStart` counts since its own
  start, not the wake's: after a show, a dev wake is stopped by the 5-minute rule, not the 2-minute
  one (the third wake above was stored with `show_ran` 1). The dev object's SQLite in
  `.wrangler/state` (gitignored) keeps its wakes, visitors' shows and salt across sessions; delete
  that folder to start a session clean.
- `wrangler dev` printed "Cloudflare collects anonymous telemetry about your usage of Wrangler"
  though `WRANGLER_SEND_METRICS=false` was set: wrangler 4.171.0 prints that banner from the
  machine's stored telemetry setting, and its dispatcher, which reads the variable first, sends
  nothing (its code; `wrangler telemetry status` says Disabled). Both configs could also say
  `"send_metrics": false`, a key of wrangler 4.171.0's schema that overrides the user's setting;
  M6 did not add it, so the variable stays the rule.
- For M9: `scripts/play.mjs` re-sends `POST /shows` every `Retry-After` (2 s) while the engine wakes,
  up to 30 times, and the Worker allows a visitor 5 starts a minute (`STARTS_PER_VISITOR`), so on a
  real wake longer than about 8 s it can meet `429 rate_limited` and fail. The game polls `/status`
  instead (Section 4). In dev the wake is immediate, so M6 did not meet it.
- For M10 and M11: a visitor whose 10th show in an hour was created but whose `201` was lost gets
  `429 visitor_hourly_limit` on the retry with the same key, since the object checks the limit
  before the engine can replay the answer. That show then runs until it is quiet. Rare; the game
  shows the limit screen. (Since M6's third review this holds once a report has counted that show,
  as a test asserts: the object cannot tell which counted show is the key's. A retry before that
  report gets the replayed `201`, which is counted then, as a test shows for a visitor's 9th show.)
- For M10: since M6's fourth review a `429 visitor_hourly_limit` or `visitor_daily_limit` that only
  Joins not counted yet (on their way, or lost) tip gives `Retry-After` 60 at most, and the day's
  `reopensAt` a minute away, so a retry then may be let through or meet a second `429` with the
  counted shows' time (an hour's oldest show, or 00:00 UTC). Since its fifth review the day's
  refusal does the same when an open show's time since the object last knew it ran tips the count
  (a visitor near their 30 minutes who has just finished a show). The limit screen should take the
  newest answer's time, and "free in 1 minute" may be followed by a longer wait. Since its sixth
  review an ended show's time that a report answered sooner may still take back tips it too, and in
  one corner (a count past 30 minutes by less than a report's round trip, milliseconds as a rule)
  "a minute" comes again at each try until the show's end is final, about 10 minutes after it
  (sooner if the container stops).
- For M9: `hostColo` in `/status` is always `null` in M6; Section 14's `cdn-cgi/trace` fetch is
  M9's. `start()` passes no `env`: Section 4's sketch has one, but nothing is configured (Section
  11: the engine makes its token key at each start).
- For M9: the rate-limit namespace ids are `"7301"` to `"7303"`; one namespace's counters are shared
  by every Worker on the account that names it. And M9 reads the real CPU time per invocation to
  compare with `limits.cpu_ms`. The `containers` block names `./engine/Dockerfile`, which M8a
  writes; it did not exist during M6.
- npm 11.16 skipped the install scripts of `esbuild` and `workerd` (its script allowlist); wrangler,
  `wrangler dev` and the dry run worked anyway. M7's CI `npm ci` may say the same.
- Here Vitest 5.1 chose its "agent" reporter on its own, which prints no console output of a test
  that passes; `npm test -- --reporter=default` prints the CPU lines.
- Running the dev engine from this session's tools: `Start-Process -WindowStyle Hidden` failed (the
  `cmd` exited at once, with no log); with `-NoNewWindow` and the Maven command in the argument
  list, `cmd` answered "The filename, directory name, or volume label syntax is incorrect."; and a
  process started from a foreground tool call ends with the call. What worked: a background task
  that runs `.tools/m6-dev-start.ps1`, which starts `cmd /c .tools\m6-dev-engine.cmd` (CRLF, the
  Maven command inside) with `-NoNewWindow` and waits for it, recording its process id; the
  children's ids come from `.tools/m6-dev-tree.ps1`. Both are scratch files, not tracked.
- Found in M6's review (2026-12-05), for M7: `cpu.test.ts` is sensitive to a busy machine. Its
  11,000 runs, warm-ups included, took 2,553 to 4,957 ms in the seven passing runs from 01:28:56 to
  01:54:41; with another program busy on this machine it passed Vitest's default limit of 5 s and
  failed with nothing wrong in what it measures (the full run of 01:27:49, and every one of the 9
  copies of the review's check with one guard undone). It now has a limit of its own, 30 s. Its margin is unchanged
  (`limits.cpu_ms` at least 20 times the dearest mean, CPU or wall), and a busy machine can fail
  that too: run alone at 01:28:21 with a longer limit, it measured a mean of 8.673 ms of wall time
  per run for `GET /engine/stats` from the copy (0.579 ms CPU; slowest run 90.3 ms) and failed
  ("expected 100 to be greater than or equal to 173.46556999999996"); run alone at 01:28:56 and
  01:29:00, it passed. M7's CI runners may be slower or busier than this machine.
- Found in M6's review: in the run of 01:42:40 the slowest single run took 27.3 ms of wall time (an
  alarm) and the first request of the process 27.1 ms, more than the 23.7 ms and 23.6 ms that
  `wrangler.jsonc`'s comment quotes from M6's two runs; 100 ms is 3.7 times 27.3 ms, where the
  comment says "more than four times" of its runs. The comment speaks of those runs only, and
  `limits.cpu_ms` (100) was left as it is. M9 compares it with the CPU time Cloudflare reports.
- Found in M6's review: `play.mjs --secrets` writes the `X-Visitor` it sent, which is the visitor
  hash only when it talks to the engine directly (M5's checks); through the Worker the hash is the
  Durable Object's, kept in its `visitor_shows`. The dev object's SQLite can be read read-only with
  `node:sqlite` from the folder given to `wrangler dev --persist-to` (`v3/do/seat-rush-dev-EngineHost/`,
  the file other than `metadata.sqlite`), as the review and the re-run did.

### Verified in M5

After M5's second review, on the code as fixed and committed with it: runs of 2026-12-04 from 14:24
to 14:44, on the same machine and in the same conditions as M5's record below. Every "Done when"
item was run again.

- `.\mvnw.cmd -B -o clean verify`, started 14:24:58: BUILD SUCCESS, 245 tests (Surefire) and 1
  (Failsafe), 0 failures. Maven's "Total time: 06:31 min", 394.16 s wall clock (`Measure-Command`),
  finished 14:31:32. No "terminating connection" line, and no `postgres` process left (looked at
  14:32:05). The 245: the 240 of the block below and 5 new: `HoldShiftRaceTests` 3 (3.797 s) and the
  review's `ReviewAwayPushAtHoldEndTests` 2 (2.218 s); `ApiContractTests` (6, 27.29 s),
  `ShowLimitsTests` (4, 0.945 s), `ShowEndKeysTests` (2, 4.317 s) and `CrowdRoutesTests` (1, 1.861
  s) changed. The 1: `PackagedJarIT` (14.93 s): `Start-Class`
  `dev.seatrush.engine.EngineApplication`, health `UP`, "Started EngineApplication in 4.049 seconds
  (process running for 4.554)". M4's seeded in-process show in the same build: `sold_out`, sold 432,
  every check 0, `outOfOrderAdmissions` 0, `checkComplete` true; the visitor's place 178, skip at
  4,000 ms, turn at 18,663 ms; 36,304 ms from creating the show to the checked result. PostgreSQL
  logged 2,689 `ERROR:` lines, all from tests at work: 2,620 `seats_one_hold_per_buyer`, 61
  `tickets_one_per_payment`, 4 `tickets_one_per_buyer`, 1 `tickets_one_per_seat`, 1
  `payments_one_live_per_hold`, the planted deadlock and `BuyerRowLockTests`' `NOWAIT` refusal.
  `ReviewReconcilerRetryTests`: 3 tries, gaps [284, 244] ms.
- `node --test "scripts/tests/*.test.mjs"` (14:32:25 to 14:32:30): 25 tests, 25 pass: the 23 before
  and the 2 of `play.test.mjs`.
- Contract tests (the first item): in that build, `ApiContractTests`, `ShowLimitsTests`,
  `CrowdRoutesTests`, `ShowEndKeysTests` and `ReviewReplayAfterEndTests`, as below; every code they
  check now with its status, `type` and `application/problem+json` ("Second review of M5", item 2).
- Ports (the second): `ManagementPortTests` (4) and `PortTests` (3) in that build, as below.
- `node scripts/play.mjs http://localhost:18080 --report http://localhost:8081 --example
  .tools/m5r2-state.example.json --secrets .tools/m5r2-play-secrets.json` against `.\mvnw.cmd -B -o
  spring-boot:test-run "-Dspring-boot.run.arguments=--server.port=18080"` (8080 was still held by
  another program at 14:34:57 and at 14:43:58). The dev engine: "Started EngineApplication in 4.845
  seconds (process running for 13.653)" at 14:39:23. The run, 14:39:45 to 14:40:22: show seed
  546781; the visitor's place 205 (202 ahead, estimate 16,833 ms, `gate_rate`; first estimate 17,000
  ms); skip `200 {"speed":8}`; the turn at 21,990 ms of show time; the suggested seat 64 held (`201`
  in 28 ms, until 142,016 ms); pay `202` after 4,022 ms (`bank_timeout`, `staged: true`); the same
  key `201` after 19 ms: ticket `Y7J-C16` (row C seat 16, Front centre), `chargeCount` 1,
  `recoveredFromTimeout` true, `settledBy` retry, `retryFoundCharge` true; ended at 48,885 ms; 31
  polls, which saw 863 seat changes and 437 admissions. The result: `sold_out`, sold 432,
  `secondTicketsRefused` 0, `seatLedgerMismatches` 0, `chargedTwice` 0,
  `chargesWithoutTicketOrRefund` 0, `ticketsWithoutOneCharge` 0, `outOfOrderAdmissions` 0,
  `checkComplete` true. Its ten checks (one more since item 4 of the second review: "a ticket was
  bought") printed `ok`, exit code 0. `shared/state.example.json` was not rewritten: the state's
  shape did not change (the same 57 paths of keys and value types).
- The limits in real time on that dev engine, 14:40:38 to 14:43:01 (the second review's script,
  copied under `.tools/` with only its first comment changed, not kept; the JUnit tests are the kept
  checks), 18 checks ok: `POST /shows` without `X-Engine-Api` `503 engine_restarting` (`Retry-After:
  10`), and one over 2 KB `400`; visitors A and B `201`, the report then `runningShows` 2 and
  `idleForMs` 0; a third visitor `503 server_full` (`running` 2, `max` 2, `retryAfterSeconds` 10,
  `Retry-After: 10`, problem details); A again `201`, and A's first show's state `ended` with
  `replaced`, read 4 ms later; B's `leave` `200`. A show never polled left the engine report 60,346
  ms after its create answered (the report read every second), `quiet`. A's second show: seat 14
  held with 119,986 ms left, `away` (`pauseLeftWallMs` 180,000), then still running 120,383 ms after
  the away answered, with no request to it; the first poll: phase `held`, `paused` false, 119,979 ms
  left (7 ms less: the time between that state and the `away`, as before); a second `away` offered
  59,614 ms; then `leave`: `visitor_left`, sold 431, every check 0, `checkComplete` true.
- The engine report: `play.mjs` read `runningShows` 0 and `idleForMs` 23,127 before its show, 1 and
  0 with it, 0 and 2,793 after; the limits run read 0 and 19,865 at its start, 2 and 0 with two
  shows, then 0 with `idleForMs` 1,143, 6,175, 11,203 and 16,236, 5 s apart (`showsStarted` 5,
  `showsEnded` 5).
- The log: `node scripts/check-log.mjs .tools/m5r2-dev-engine.log .tools/m5r2-play-secrets.json
  --from "The first API request"` (14:43:23): 11 lines from the first request to the end of the
  limits run, 10 of them log lines (the designed first-request address, and the shows' ending and
  end lines); none of the 8 values searched for, no other IP address, no line per request. The same
  with the limits run's values, one file per visitor (16 values each: a visitor hash, a token, its
  mac and the run's 13 keys; its 5 visitor hashes and 4 tokens all searched): nothing found. The
  whole log (134 lines) adds only the embedded PostgreSQL's own listen addresses, as before.
- The dev engine was stopped by the process id of its JVM (14:43:43; Maven's JVM and its `cmd` then
  ended by themselves), and its PostgreSQL with `pg_ctl stop -m fast` on its own data directory
  (14:43:50); no `postgres` process was left (looked at 14:43:58).
- `.\mvnw.cmd -B -o -pl engine -Pnative package -DskipTests` (14:44:14 to 14:44:37, after the dev
  engine had stopped): BUILD SUCCESS, `process-aot` generating
  `EngineApplication__ApplicationContextInitializer`, as in "Review of M5", item 1.

After M5's review, on the code as fixed and committed with it: runs of 2026-12-04 from 09:46 to
09:57, on the same machine and in the same conditions as M5's record below. Every "Done when" item
was run again.

- `.\mvnw.cmd -B -o clean verify`, started 09:46:25: BUILD SUCCESS, 240 tests (Surefire) and 1
  (Failsafe), 0 failures. Maven's "Total time: 05:16 min", 317.72 s wall clock (`Measure-Command`),
  finished 09:51:43. No "terminating connection" line, and no `postgres` process left (looked at
  09:51:46). The 240: the 232 of M5's record below (its 6 untracked tests now committed) and 8 new:
  `ReviewReplayAfterEndTests` 2 (21.92 s), `ShowEndKeysTests` 2 (4.299 s), `PayAfterEndTests` 3
  and `ExtendWhileAwayTests` 1 (2.478 s); `ApiContractTests` (6, 20.77 s) and `ShowLimitsTests`
  (4, 0.891 s) changed. The 1: `PackagedJarIT` (7.623 s): `Start-Class`
  `dev.seatrush.engine.EngineApplication`, health `UP`, "Started EngineApplication in 2.564
  seconds (process running for 2.827)". M4's seeded in-process show in the same build: `sold_out`,
  sold 432, every check 0, `outOfOrderAdmissions` 0, `checkComplete` true; the visitor's place 178,
  skip at 4,000 ms, turn at 18,623 ms; 36,227 ms from creating the show to the checked result.
  PostgreSQL logged 2,587 `ERROR:` lines, all from tests at work: 2,498 `seats_one_hold_per_buyer`,
  81 `tickets_one_per_payment`, 4 `tickets_one_per_buyer`, 1 `tickets_one_per_seat`, 1
  `payments_one_live_per_hold` (from `ReviewTwoKeysInsertRaceTests`: the branch it is there to
  run), the planted deadlock and `BuyerRowLockTests`' `NOWAIT` refusal. `ReviewReconcilerRetryTests`:
  3 tries, gaps [206, 576] ms.
- `node --test "scripts/tests/*.test.mjs"` (09:57:26): 23 tests, 23 pass.
- Contract tests (the first item): in that build, `ApiContractTests`, `ShowLimitsTests`,
  `CrowdRoutesTests`, `ShowEndKeysTests` and `ReviewReplayAfterEndTests`: every engine route and
  code as below, the 2 KB limit now with a valid body (sized and chunked `400`, 2,048 bytes `201`),
  the keys of an ended show, and the crowd routes `404` without the profile.
- Ports (the second): `ManagementPortTests` (4) and `PortTests` (3) in that build, as below.
- `node scripts/play.mjs http://localhost:18080 --report http://localhost:8081 --example
  .tools/m5fix-state.example.json --secrets .tools/m5fix-play-secrets.json` against `.\mvnw.cmd -B -o
  spring-boot:test-run "-Dspring-boot.run.arguments=--server.port=18080"` (8080 was still held by
  another program at 09:57:15). The dev engine, started by the plugin's `default-cli` execution with
  the dev app: "Started EngineApplication in 2.144 seconds (process running for 6.821)" at 09:53:08.
  The run, 09:53:22 to 09:53:58: show seed 956196; the visitor's place 151 (148 ahead, estimate
  12,333 ms, `gate_rate`; first estimate 12,500 ms); skip `200 {"speed":8}`; the turn at 16,768 ms
  of show time; the suggested seat 61 held (`201` in 23 ms, until 136,791 ms); pay `202` after
  4,011 ms (`bank_timeout`, `staged: true`); the same key `201` after 7 ms: ticket `BGR-C13` (row C
  seat 13, Front centre), `chargeCount` 1, `recoveredFromTimeout` true, `settledBy` retry,
  `retryFoundCharge` true; ended at 44,885 ms; 31 polls, which saw 862 seat changes and 434
  admissions. The result: `sold_out`, sold 432, `secondTicketsRefused` 0, `seatLedgerMismatches` 0,
  `chargedTwice` 0, `chargesWithoutTicketOrRefund` 0, `ticketsWithoutOneCharge` 0,
  `outOfOrderAdmissions` 0, `checkComplete` true. Its nine checks printed `ok`, exit code 0.
  `shared/state.example.json` was not rewritten: the state's shape did not change.
- The limits in real time on that dev engine, 09:54:05 to 09:56:27 (a scratch script under
  `.tools/`, not kept; the JUnit tests are the kept checks), 16 checks ok: visitors A and B `201`; a
  third visitor `503 server_full` (`running` 2, `max` 2, `retryAfterSeconds` 10, `Retry-After:
  10`); A again `201`, and A's first show's state `ended` with `replaced`, read 3 ms later; B's
  `leave` `200`. A show never polled left the engine report 60,569 ms after its create answered
  (the report read every second), `quiet`. A's second show: seat 157 held with 119,986 ms left,
  `away` (`pauseLeftWallMs` 180,000), then 120,021 ms with no request to it: still running; the
  first poll: phase `held`, `paused` false, 119,969 ms left (17 ms less: the time between that
  state and the `away`, as M5 found below); a second `away` offered 59,970 ms; then `leave`:
  `visitor_left`, sold 431, every check 0, `checkComplete` true.
- The engine report: `play.mjs` read `runningShows` 0 and `idleForMs` 14,145 before its show, 1
  and 0 with it, 0 and 2,615 after; the limits run read 2 with two shows, then 0 with `idleForMs`
  475, 5,500, 10,519 and 15,539, 5 s apart (`showsStarted` 5, `showsEnded` 5).
- The log: `node scripts/check-log.mjs .tools/m5fix-dev-engine.log .tools/m5fix-play-secrets.json
  --from "The first API request"` (09:56:37): 11 lines from the first request to the end of the
  limits run, 10 of them log lines (the designed first-request address, and the shows' ending and
  end lines); none of the 8 values searched for, no other IP address, no line per request. The
  whole log (135 lines) adds only the embedded PostgreSQL's own listen addresses, as before.
- The dev engine and its PostgreSQL were stopped by the process ids started (09:57:10); no
  `postgres` process was left.

M5's own record, from before its review (corrected where the review found it wrong):

All from runs on 2026-12-04 (times in +08:00) on this Windows 11 machine (an 8-core, 16-thread AMD
Ryzen 7 9850X3D, 31.1 GB of memory), from Windows PowerShell 5.1 after `. .\scripts\env.ps1`, on the
JVM (Temurin 25.0.5.1+2), with Node 26 for the scripts. They describe this machine and the JVM, not
production, the Worker or the native image. The JUnit API tests run the API's shows small (one row
of 4 seats, no bots) on a wall clock moved by hand, with the shipped limits (`ARCHITECTURE.md` 12,
"The API tests as built"); the dev-engine runs are real time with the shipped settings (432 seats,
3,000 bots).

- `.\mvnw.cmd -B clean verify`, started 08:03:57: BUILD SUCCESS, 232 tests, 0 failures. Maven's
  "Total time: 04:34 min", 275.46 s wall clock (`Measure-Command`), finished 08:08:33. No
  "terminating connection" line, and no `postgres` process left (looked at 08:08:53). The 232: M4's
  221 (6 of them in the four untracked `Review*` classes of the third M3 review, one bound of which M5
  changed in the working tree, "Found in M5"), and 11 new: `ApiContractTests` 6, `ShowLimitsTests` 4,
  `CrowdRoutesTests` 1. `ManagementPortTests` (4) and `PortTests` (3) were extended, one test of each
  of `ManagementPortTests` and `ShippedSettingsTests` renamed. Surefire's times: `ApiContractTests`
  20.56 s, `PortTests` 6.084 s, `CrowdRoutesTests` 1.033 s, `ShowLimitsTests` 0.922 s (its clock
  moved by hand), `ManagementPortTests` 0.641 s. M4's seeded in-process show, run on M5's `LiveShow`
  in the same build: `sold_out`, sold 432, every check 0, `outOfOrderAdmissions` 0, `checkComplete`
  true; the visitor's place 178, skip at 4,000 ms, turn at 18,688 ms; 36,207 ms from creating the show
  to the checked result (M4's three records: 36,138 to 36,217 ms). PostgreSQL logged 2,533 `ERROR:`
  lines, all from tests at work: 2,464 `seats_one_hold_per_buyer`, 61 `tickets_one_per_payment`, 4
  `tickets_one_per_buyer` (M4's 3 and M5's `payment_refunded` case), 1 `tickets_one_per_seat`, 1
  `payments_one_live_per_hold`, the planted deadlock and `BuyerRowLockTests`' `NOWAIT` refusal. The
  two full runs before it failed only on the untracked reviewer test of "Found in M5" (its gaps in
  this run: [221, 385] ms). After it, one line of `LiveShow.ended` was wrapped at 120 characters
  (whitespace only; `test-compile` again at 08:10:04, no error).

- Every engine route and every engine code of Section 5's table, over HTTP on random ports
  (`ApiContractTests`, `ShowLimitsTests`, `CrowdRoutesTests`; each code checked with its status,
  `type` and `application/problem+json`, except `payment_in_progress`, `show_ended` and
  `server_full`, checked for their status and code only until M5's second review, item 2, which
  made this true). Routes: `POST /shows` (`201`, and its replay with
  `Idempotency-Replayed: true` and the same token made again), `GET /state` (the cursor: `0` at
  create, `1` after the visitor's admission with `admitted: [[3000,1]]`, `2` after their hold with
  `changes: [[3000,2,"held"]]`, nothing again from `2`), `skip` (`200 {speed: 8}`, the visitor kept in
  the queue by planting every seat as held), `turn/extend` (10 times, `extensionsLeft` 9 to 0),
  `holds` (`201`, seat 2 until 123,000 ms, 10 extensions, `fellBack: false`), `holds/{id}/extend`
  (243,000 ms, 9 left), `holds/{id}/release` (`200 {seatId: 3}`, then a new turn), `payments` (the
  staged `202` after at least 4,000 ms, then the retry's `201`: `chargeCount` 1,
  `recoveredFromTimeout` true, `settledBy` retry, `retryFoundCharge` true; the replay the same body
  with `Idempotency-Replayed`), `GET /payments/{id}` (`captured`, `staged` true, the ticket), `away`
  (`200 {pauseLeftWallMs: 180000}`), `leave` (`200 {endReason: "visitor_left"}`), and the crowd
  routes with the `loadtest` profile. Codes: `invalid_request` (bad JSON, an array, a wrong type, an
  unknown field, a body over 2 KB (a case that passed for the wrong reason: "Review of M5", item 3), an unknown seat, a bad `fallback`, a bad hold id in a path and in
  a payment's body, a payment that is not the buyer's, `since=-1`, a bad key, a visitor of 2
  characters), `idempotency_key_missing`,
  `unauthorized` (none, a wrong mac, not a token, another show's buyer's), `show_not_found` (unknown
  and malformed ids), `not_in_queue`, `not_your_turn`, `seat_taken` (with `nextBest` 3),
  `already_holding`, `sold_out`, `hold_expired`, `payment_in_progress`, `payment_refunded` (with a
  `refund.status`), `no_extensions_left`, `request_in_progress`, `show_ended` (with `endReason`),
  `idempotency_key_reused` (another route with the key, and the same route with another body),
  `amount_mismatch`, `engine_restarting` (version 2, and none; `Retry-After: 10`), `server_full` and
  `internal_error` (with an `errorId`). Without the profile the two crowd routes answer `404` as
  problem details, as do an unknown path and `GET /shows`. The whole show's result over HTTP: `visitor_left`, sold 1, every check
  0, `outOfOrderAdmissions` 0, `checkComplete` true.
- The ports (`ManagementPortTests`, `PortTests`, random ports): `/actuator/health`, its readiness
  group, `/actuator/engine` and `/actuator` answer `404` on the API port, and `/bank/*` as before;
  `/api/v1/status`, `/api/v1/shows` and `/api/v1/shows/{id}/state` answer `404` on 8081, and on the
  bank's port with `/api/v1/test/crowds` and `/actuator/engine`; 8081 serves health and the engine
  report, and answers `404` for every other endpoint, the links page, `/actuator/shutdown`,
  `/actuator/engine/x`, `/`, `/error`, `/actuator/health/../env` and `/actuator/%65ngine`.
- `node scripts/play.mjs http://localhost:18080 --report http://localhost:8081 --example
  shared/state.example.json --secrets .tools/play-secrets.json` against `.\mvnw.cmd -B -o
  spring-boot:test-run "-Dspring-boot.run.arguments=--server.port=18080"` (not 8080, which another
  program still holds, "Found in M5"). The dev engine: "Started EngineApplication in 2.327 seconds
  (process running for 6.816)" at 07:44:02, this Windows machine, JVM. The run, 07:44:16 to 07:44:56:
  show seed 758286; the visitor's place 172 (170 ahead, estimate 14,167 ms, `gate_rate`; first
  estimate 14,250 ms); skip `200 {"speed":8}`; the turn at 18,301 ms of show time; the suggested seat
  32 held with `next_best` (`201` in 22 ms, until 138,322 ms); pay `202` after 4,013 ms
  (`bank_timeout`, `staged: true`); the same key again `201` after 18 ms: ticket `5K3-B8` (row B seat
  8, Front left), `chargeCount` 1, `recoveredFromTimeout` true, `settledBy` retry, `retryFoundCharge`
  true; done at 22,384 ms; ended at 50,581 ms; 35 polls, which saw 863 seat changes and 440
  admissions in the stream. The result:

  ```
  {"endReason":"sold_out","seats":432,"sold":432,"durationWallMs":34346,"durationShowMs":47495,
   "secondTicketsRefused":0,"seatLedgerMismatches":0,"chargedTwice":0,
   "chargesWithoutTicketOrRefund":0,"ticketsWithoutOneCharge":0,"refunds":0,"triedTakenSeats":63,
   "races":0,"paymentsRetried":35,"outOfOrderAdmissions":0,
   "yourWait":{"estimateMs":14250,"actualMs":15122,"skipped":true},
   "estimateError":{"buyers":2,"medianAbsMs":9,"p90AbsMs":10,
    "fastForwarded":{"buyers":438,"medianAbsMs":889,"p90AbsMs":966},"noEstimate":0},
   "checkComplete":true}
  ```

  Its nine checks printed `ok`, exit code 0. `shared/state.example.json` is the state it polled just
  after the `202` (phase `paying`, cursor 586, show time 22,353 ms), its arrays then put on one line
  each by the same script's formatter (the values checked equal before and after).
- The limits in real time on that dev engine, 07:46:48 to 07:48:55 (a scratch script, not kept; the
  JUnit tests are the kept checks): visitors A and B `201`; a third visitor `503 server_full`
  (`running` 2, `max` 2, `retryAfterSeconds` 10, `Retry-After: 10`); A again `201`, and A's first show
  ended `replaced` 8 ms later; B's `leave` `200`. A's second show: seat 6 held, the state at 22,046 ms
  of show time with 119,985 ms left on the hold, `away` (`pauseLeftWallMs` 180,000), then 120,000 ms
  of wall time with no request at all: the show still running, phase `held`, `paused` false after the
  first poll, show time 142,070, the hold until 262,035, so 119,965 ms left (20 ms less: the time
  between that state and the `away`, and the pull's millisecond rounding; on the clock moved by hand
  the two are equal, below); every other seat sold meanwhile (431); a second `away` offered 59,996 ms;
  then `leave`: `visitor_left`, sold 431, `secondTicketsRefused` 0, `chargedTwice` 0,
  `outOfOrderAdmissions` 0, `checkComplete` true, its one hold released at the end.
- Quiet in real time: `play.mjs`'s first attempt (07:44:07) stopped on a bug of its own after one
  poll (a `const` used before its line, fixed), leaving its show (seed 660545, created at 07:44:08)
  unpolled; the engine ended it `quiet` at 07:45:08.354, about 60 s after that poll, with 431 seats
  sold and its bots never stopped (no sell-out, no 3:00). The JUnit check: on the clock moved by hand, still running 59.9 s
  after the last poll, `quiet` at 60.1 s (`ShowLimitsTests`).
- The engine report (`/actuator/engine`, read by `play.mjs --report` and a scratch watcher): before any
  show `runningShows` 0, `idleForMs` 5,755, `showRanSinceStart` false; with the first show
  `runningShows` 1, `idleForMs` 0; with both 2; then, with neither, every 5 s from 07:45:09: `idleForMs`
  1,354, 6,383, 11,404, 16,424, 21,452 and 26,473, `showsStarted` 2, `showsEnded` 2, `buyers` 5,299,
  `seatRequests` 971, `seatRequestP95Ms` 2. In `ShowLimitsTests` on the clock moved by hand:
  `runningShows` 1 and `idleForMs` 0 with a show (its `visitor` the test's hash, `runningForMs` at
  least 1,500 after 1,500 ms), 0 after its end, and `idleForMs` exactly 5,000 more after 5,000 ms.
- The away rule exactly (`ShowLimitsTests`, the clock moved by hand): a hold with 120,000 ms left, then
  `away`: its end pushed by 180,000 ms in `seats`; then 120,000 ms without a poll (past the 60 s quiet
  rule and the hold's own 2 minutes): the show running, the seat `HELD`; the first poll: 120,000 ms
  left (show time 3,000 then 123,000), `paused` false, `seats` agreeing; a second `away` offered
  60,000 ms. A third show `503` and the replaced first show's result `replaced`, as above.
- The log (`node scripts/check-log.mjs .tools/m5-dev-engine.log .tools/play-secrets.json --from "The
  first API request"`): the dev engine's log from its first API request to the end of both shows
  (07:44:08 to 07:45:08), 5 lines, 4 of them log lines: the first request's address
  (`0:0:0:0:0:0:0:1`, designed, once per start), the bots' stop and the end of the played show, and
  the end of the quiet one; none of the 8 values searched for (the visitor hash, the buyer token, its
  mac, and the keys of the 5 `POST`s, 4 of them distinct: the pay and its retry share one), no other
  IP address, no line per request. The whole log (128 lines, the start-up included) adds only the embedded PostgreSQL's own
  listen addresses (`::1`, `127.0.0.1`), logged at 07:44:00 before any request. During a whole show
  over HTTP in `ApiContractTests` (the clean verify above), the test log had 3 lines: the show's
  ending and its end, and the end of an earlier test's show; none with the token, its mac, the visitor
  hash, either key, `/api/v1/shows`, `GET ` or `POST `, and none with an IP address.

### Review of M5 (2026-12-04): each problem reproduced, then fixed

An independent review re-ran every "Done when" check of M5 (all matched) and found no false number
here, but failed M5 on two must-fix problems; it also found five minor ones. Each was checked here
first, on a copy of the committed code (`git archive HEAD` under `.tools/`) or on the code with one
change, then fixed, with a test that fails on the code before the fix. A session that had begun the
fixes stopped at 08:57, leaving uncommitted changes for item 2 (`ShowsController`, `PaymentService`,
`BankCharge` and `ShowEndKeysTests`); they were read again, kept, and finished here. All times
+08:00, on this machine, PowerShell after `. .\scripts\env.ps1`.

1. Must-fix: the engine jar did not start. Reproduced on HEAD's copy (09:16:40 to 09:16:45,
   `package -DskipTests`): the manifest's `Start-Class` was `dev.seatrush.engine.DevEngineApplication`,
   the jar had no such class, and `java -jar` stopped with `ClassNotFoundException`. `-Pnative
   package -DskipTests` on the same copy (09:16:58 to 09:17:06) stopped in `process-aot` on the same
   missing class, so M8a's native image would not have built either. Spring Boot's parent POM passes
   `spring-boot.run.main-class` (by default `start-class`) to every goal of
   `spring-boot-maven-plugin`, `repackage` and `process-aot` included. Fixed in `engine/pom.xml`:
   `start-class` names `EngineApplication`, and the dev app is named only for goals run from the
   command line (the plugin's `default-cli` execution, `spring-boot:test-run` among them). New:
   `PackagedJarIT`, run by Failsafe in `verify` after `package`: the jar's `Start-Class` is the
   engine, no class from `src/test` is in it, and `java -jar` starts it on free ports against the
   test database, health `UP`. It failed on HEAD's copy (09:21:12 to 09:21:25: expected
   `EngineApplication`, but was `DevEngineApplication`) and passed on the fix (finished 09:20:43, in
   7.513 s: "Started EngineApplication in 2.374 seconds", health `UP`). `-Pnative package
   -DskipTests` on the fix (09:21:36 to 09:21:50): BUILD SUCCESS, `process-aot` generating
   `EngineApplication__ApplicationContextInitializer` (the native image itself needs GraalVM, M8a's).
   The dev engine still starts with `spring-boot:test-run` ("Verified in M5"). The false sentences
   ("Found in M5", `ARCHITECTURE.md` Section 13, the POM's comment) are corrected.
2. Must-fix: once a show had ended, a used idempotency key was not honoured (D12): every `POST` to
   it answered `410 show_ended` before the key was looked at, so a lost `201` could not be replayed
   and "Try again" after the callback got `410`, not its ticket. Reproduced on HEAD's copy (finished
   09:15:25): the review's `ReviewReplayAfterEndTests` (2) and the stopped session's
   `ShowEndKeysTests` (2), 4 tests, 4 failures, each "expected: 201" but `410`; in the second
   `ShowEndKeysTests` test the show's result then had `chargesWithoutTicketOrRefund` 1, sold 0,
   `checkComplete` false. Fixed: the key decides first. An action's work runs inside its keyed
   call, so an ended show replays a stored answer, and a new key gets `410 show_ended`, kept with the
   key. A pay request to an over show (ending, which the show refuses with `show_ended`, or ended)
   goes to `PaymentService.payAfterEnd`: it claims the key, and takes the payment of a key a `202`
   left retryable to its answer without a new payment or charge, as the reconciler would: the bank
   key's charge, found, is settled as found (`BankCharge.asFound`, so `retryFoundCharge: true`), and
   no charge voids the key and cancels the payment (`410`). `ARCHITECTURE.md` Section 5 ("As built in
   M5") and 6.4 say so. Tests: the review's `ReviewReplayAfterEndTests`, kept as written;
   `ShowEndKeysTests` (2, over HTTP; its second test now also checks that the show was still ending,
   its payment `UNKNOWN`, when "Try again" came); `PayAfterEndTests` (3, the payment service). On the
   fix, all 15 API tests passed (09:17:30): "Try again" after the callback and the end `201`,
   `settledBy` callback; the stored `201` replayed; in `ShowEndKeysTests` "Try again" `201`,
   `settledBy` retry, `retryFoundCharge` true, the result sold 1, `paymentsRetried` 1, every check
   0, `checkComplete` true. The three classes that changed, again at 09:30:33 to 09:31:10: 11 tests,
   0 failures. Copies with one change each: without the guard that only a running show charges,
   `PayAfterEndTests`' first test failed (an over show charged; 09:42:51 to 09:43:40); without
   `asFound()`, its second test and `ShowEndKeysTests`' second failed on `retryFoundCharge`
   (09:43:40 to 09:44:29).
3. Minor: the contract test for the 2 KB body limit passed for the wrong reason (its oversized body
   had an unknown field, refused anyway). Reproduced: HEAD's test on a copy without either size
   check in `ApiRequests.body` passed (09:52:29 to 09:52:47). Fixed in `ApiContractTests`: a valid
   hold body padded with spaces to 2,049 bytes is refused (`400`, "The body is over 2 KB."), sent
   with its length and sent chunked (no length, so only the read can refuse it); the same body cut to
   2,048 bytes holds the seat (`201`). Without the read's check (09:44:29 to 09:45:02) the chunked
   body held seat 2 (`201`), and without both checks (09:45:02 to 09:45:34) the sized one did: the
   test failed both times. The engine was right as built.
4. Minor: two sentences of M5's Status entry were wrong. The untracked `ReviewReconcilerRetryTests`
   failed in both of M5's first two full runs, not once ("Found in M5" had it right), and not every
   fix found on the way was covered: no test covers `spring-boot:test-run`. Corrected in place, with a
   note.
5. Minor, found by reading: `ShowLimitsTests`' quiet test could fail by timing. It moved the clock
   past the 60 s and then waited for the end by polling; a poll handled before the show's next look
   at the clock starts the 60 s again, and the clock never moves again. Reproduced on a scratch copy
   (09:38:47 to 09:40:11; `QuietWaitScratchTests` under `.tools/`, not kept, since it holds the
   show's clock's private lock by reflection so that the conductor cannot look until a poll is in):
   M5's wait failed, "The state never matched", after 59,998 ms, the show at 63,100 ms of show time
   still in `turn`; the fixed wait, under the same hold, saw the show end `quiet` 38 ms after letting
   it go. Fixed: the test waits on the show's result (`LiveShow.result()`), not by polling, and polls
   only once the show has ended. The engine is right as built: a poll is the page saying it is alive.
6. Minor, found by reading: a hold extension and `away` could race. An away whose push ran between
   an extension's statement and its write to memory lost the push in memory. Reproduced with a new
   test, `ExtendWhileAwayTests` (a stand-in seat service holds the extension up after its statement
   while the away runs), before the fix (09:38:47 to 09:39:09): memory had the hold until 40,500 ms,
   the database until 220,500 (the push); at 41,500 ms, within the pause, the visitor was back
   choosing (`turn`) while seat 1 stayed `HELD` for them, and after their return they had no hold
   (failure: "the hold's end in memory: expected 220500L but was 40500L"). Fixed: the visitor's
   extension runs under the lock that already serialized the pause's push and pull
   (`LiveShow.pauseShifts`), so each statement's end is in memory before the next one runs. After
   the fix (09:39:52 to 09:41:13): the away waited for the extension; memory and database 220,500;
   at 41,500 ms `held`, seat 1 `HELD`; back: held until 81,500 in both, the 40,000 ms left at the
   away. That run's cleanup then timed out after the assertions had passed: with the hold kept, the
   visitor got a new turn on a clock that no longer moved; the test now ends its show with `leave`.
7. Minor: the log checker missed compressed IPv6 addresses. Reproduced with HEAD's
   `scripts/check-log.mjs` on a log with `2001:db8::5`, `fe80::1`, `[2001:db8:0:1::7]:443` and
   `::ffff:c000:280`: "nothing found", exit 0. Fixed: each run of hex digits, colons and dots that
   holds a colon goes through Node's own `net.isIPv6` (also without a full stop or a single colon
   after it); a run without a hex digit is not an address (the fix's first version flagged Spring's
   banner, ":: Spring Boot ::", in M5's dev log). New: `scripts/tests/check-log.test.mjs`, 23 tests
   (`node --test "scripts/tests/*.test.mjs"`; `CHECK_LOG_SCRIPT` runs them on another copy): on the
   fix 23 pass; on HEAD's checker 16 pass and 7 fail, the compressed forms (both first between 09:28
   and 09:30, and again at 09:57); without the hex-digit rule 22 pass and the banner fails. M5's dev log with `--from "The first API
   request"` still holds only the designed line; the whole log, only the embedded PostgreSQL's two
   listen-address lines, as M5 found.

### Second review of M5 (2026-12-04): each problem reproduced, then fixed

An independent review re-ran every "Done when" check of M5 on a clean build (all passed again) and
found the seven findings of the first review fixed, but failed M5 on one must-fix problem; it also
found three minor ones. Each was reproduced here first, on HEAD (e9af8b5) or on a copy of it under
`.tools/` (`git archive HEAD`), then fixed. All times +08:00, on this machine, PowerShell after `.
.\scripts\env.ps1`.

1. Must-fix: the away's push raced with the conductor (D19, `ARCHITECTURE.md` 6.1, "As built in M5":
   memory keeps the end the database has). `away()` decided the push under the show's lock, then ran
   it (the database's `PUSH_HOLD` first, memory second) with no busy mark on the visitor. In
   between, the conductor found the hold's time up from the old end in memory, found the hold
   standing (`HOLD_STANDING` does not read the end) and sent the visitor back to choosing: memory
   then had no hold, while the database kept the seat held for them until the pushed end, 3 minutes
   on, so every new hold of theirs answered `already_holding` and nobody else could buy the seat.
   Reproduced on HEAD (14:05:53 to 14:06:26) with the review's `ReviewAwayPushAtHoldEndTests`: 2
   tests, 1 failure, with the review's numbers (held until 20,500; away at 20,499 ms; the database's
   end 200,500; after the away, phase `turn` with no hold; seat 1 `HELD` until 200,500; a hold on
   seat 2 `AlreadyHolding`); its control passed. Checking the other paths that move or end a hold
   found the same end state three more ways, each shown by a new test in `HoldShiftRaceTests`: the
   push of a hold made while away (`pushIfAway`) had no busy mark either (its push held up after its
   statement while show time passes the hold's own end); and a pay request answered `hold_expired`
   sent the visitor back to choosing at once, while the away's push, or the visitor's extension (a
   race there since M4), having read show time 1 ms before the hold's end, waited for the seat's row
   and then moved the end on in the database (the test's transaction keeps the row locked `FOR
   UPDATE`; in the engine a statement can wait so for a connection or another transaction's lock).
   Fixed in `LiveShow`: every statement that moves the visitor's hold's end runs with the visitor
   marked busy, from the lock section that decides it (so before it reads show time) until its end
   is in memory (`shiftVisitorHold`: the away's push, the push of a hold made while away and the
   pull at the first poll; the extension had its mark already); and a pay request's `hold_expired`
   sends an HTTP buyer back to choosing only when nothing else of theirs is running and the hold's
   end in memory has passed, otherwise the conductor decides at its next look. On HEAD's copy
   (14:18:41 to 14:19:09) the review's test and `HoldShiftRaceTests`: 5 tests, 4 failures, the four
   races, each `expected: "held"` but was `"turn"` (the control passed); on a copy with the busy
   marks only (14:19:09 to 14:19:37): 2 failures, the two pay-request races; on the fix (14:17:36 to
   14:18:16, with `ExtendWhileAwayTests`): 6 tests, 0 failures, and after each race the visitor
   holds the seat with the database's end in memory (200,500 after the away's push and after the
   push of a hold made while away, 40,500 after the extension). The pull is marked busy by the same
   rule, though while it runs memory has the later end, so no test fails without that mark.
   `ARCHITECTURE.md` 6.1 ("As built in M5") and Section 12 say so. The review's test is kept as
   written.
2. Minor: M5's record below said each code was checked "with its status, `type` and
   `application/problem+json`", but `payment_in_progress`, `show_ended` and `server_full` were
   checked for their status and code only (the engine's answers were right). Fixed in the tests: the
   check (`assertCode`) moved to `ApiClient`, and `ApiContractTests`, `ShowLimitsTests`,
   `ShowEndKeysTests` and `CrowdRoutesTests` use it for every code they check. The five API classes
   (14:21:35 to 14:22:46): 15 tests, 0 failures. `ARCHITECTURE.md` Section 12 had the same sentence;
   both now say what changed.
3. Minor: the Status entry "M5 reviewed and fixed" said each problem was "fixed with a test that
   fails on the code before the fix"; item 4 of "Review of M5" (two sentences) has no test, and item
   5 was reproduced with a scratch test that was not kept, its fix changing the test itself.
   Corrected in place, with a note.
4. Minor: `scripts/play.mjs` could exit 0 with no ticket. If the show ended before the visitor paid
   (a sell-out while waiting with `--no-skip`), its four payment checks were never added, and "the
   state's ticket is the one bought" compared two missing tickets. Reproduced at 14:23:00 with the
   review's stand-in engine (a scratch script): no ticket, four `ok` lines, exit code 0. Fixed: a
   check "a ticket was bought", and the comparison needs a ticket. New:
   `scripts/tests/play.test.mjs` (2 tests, each with a stand-in engine served by the test;
   `PLAY_SCRIPT` runs them on another copy): on HEAD's script (14:24:23 to 14:24:28) 1 pass (a whole
   show, the control) and 1 fail (exit code 0, expected 1); on the fix (14:24:08) 2 pass; the
   review's stand-in again (14:24:33): "FAILED a ticket was bought", exit code 1.

### Third review of M5 (2026-12-04): passed; its test committed, one finding moved to M10

An independent review re-ran every "Done when" check of M5 on a clean build and passed M5. Its
numbers: 245 tests and 1 integration test, 0 failures (14:56:22 to 15:02:31); the node tests, 25 of
25; `play.mjs` on 18080, 10 checks `ok`; its own real-time run of the limits and of keys after a
show's end, 23 of 23; the log check clean. It found the findings of both earlier reviews fixed, and
the second review's fix sound: every busy mark is ended under the show's lock, the locks are taken in
one order (`pauseShifts`, then the show's lock) with no transaction held while waiting, no wake-up is
lost, and no visitor is left stuck. It reported two problems. Times below are +08:00, on this
machine, PowerShell after `. .\scripts\env.ps1`.

1. Should-fix, closed: the second half of the condition that the second review put in
   `afterPayment` (a pay request's `hold_expired` sends an HTTP buyer back to choosing only when
   nothing else of theirs is running and the hold's end in memory has passed) had no test.
   `HoldShiftRaceTests` has the pay request answer while the shift still waits for the seat's row,
   so the busy mark decides alone. In the other order, the shift's end lands in the database and in
   memory, and its busy mark ends, between the pay request finding the hold run out and the show
   reading its answer: the pay request still writes its answer to the database in between, and a
   shift reads show time before it gets a connection, so both can be held up there. The review's
   `ReviewPayAnswerAfterShiftTests` (2 tests) makes that order with a stand-in payment service that
   holds the answer back. The review ran the whole engine suite on a copy of HEAD (75c1b6d) whose
   only change takes that half out (`LiveShow.java` line 1340): 247 tests, 2 failures, both in its
   new test. Run here: on HEAD with the test (15:24:34 to 15:24:58), 2 tests, 0 failures, the
   visitor holding seat 1 with the database's end in memory (200,500 after the away's push, 40,500
   after the extension); on the review's copy (`git diff --no-index` shows that line as its only
   change in `engine/src`; 15:25:07 to 15:25:30), 2 tests, 2 failures, `expected: "held"` but was
   `"turn"`. Kept as written and committed; `ARCHITECTURE.md` Section 12 names it. No engine code
   changed.
2. Minor, moved to M10: a poll sent before `POST /away` but handled after it ends the pause. The
   engine takes every `GET /state` as the page coming back (`ShowsController.state` calls
   `polled`), and the page polls once a second and sends the away when it hides, so a poll in flight
   at that moment can end the pause at once: the hold's end is pulled back and runs again, and the
   quiet rule counts 60 s from that poll. A visitor hidden for between 1 and 3 minutes could come
   back to a show ended `quiet`. Shown from the code only; no test ran it. The fix is a protocol
   choice: an explicit back signal, or a sequence number on polls that the away carries.

### Found in M5, for later sessions

- `.\mvnw.cmd spring-boot:test-run` had stopped working since M4's review, which added a second test
  class with a `main` (`ParallelismProbe`): "Unable to find a single main class from the following
  candidates [dev.seatrush.engine.ParallelismProbe, dev.seatrush.engine.DevEngineApplication]" (07:43,
  the first dev start). `engine/pom.xml` then named the dev app in `spring-boot.run.main-class`, and
  this note said that only the plugin's run, start and test-run goals read it (from the plugin's
  descriptor), so the jar's main class stayed `EngineApplication`. That was false: Spring Boot's
  parent POM passes the property to every goal of the plugin, so the jar's `Start-Class` named the dev
  app, which is only in `src/test`, and the jar did not start ("Review of M5", item 1, which fixed it
  and added `PackagedJarIT`). The second start (begun 07:43:52) worked. No test covers the Maven goal
  itself; the dev-engine runs are its check.
- Port 8080: `Get-NetTCPConnection` showed `127.0.0.1:8080` held by a `python` process (PID 49328)
  at the start of the session and again at 08:00:17; the dev engine ran on 18080. M1's and M3's
  checks on 8080 and M5's play run still wait for the port.
- A state could show `phase: "turn"` with `admitted: []` (`ApiContractTests`, the run of 07:39:29 to
  07:40:04): the admission entered the stream after the admission's write, and the state read the
  stream before the view. Now the admission enters the stream with the turn, under the show's lock,
  and the state reads the view first (`ARCHITECTURE.md` Section 5, "As built in M5").
- A show that ended before its doors opened reported `durationShowMs: -3000` (`ShowLimitsTests`, a
  show replaced at once, in the same run). Both durations are now 0 for such a show.
- On a clock moved by hand, a crowd buyer who joined after the doors waited out the join's 5 s, since
  the conductor looks only when show time moves (`CrowdRoutesTests`, the same run); on real time it
  would have waited up to a look (50 ms). A join now wakes the conductor.
- `ReviewCapturedBeforeHoldEndTests` (M4's review, kept as written) reads `LiveShow.visitorPaymentAtMs`
  by reflection; M5 first moved that time onto each HTTP buyer and the test failed (the run of
  07:30:41 to 07:32:55, `NoSuchFieldException`). The field is kept for the visitor; a crowd's buyers
  keep their own. The same run failed `ShippedSettingsTests` on the exposure list, now
  `health,engine` on purpose.
- The untracked `ReviewReconcilerRetryTests` (the third M3 review's) failed in both of M5's first two
  full runs (`aReconcilerBankCallThatGetsNoUsableAnswerIsTriedThreeTimesInAll`). The first `clean
  verify`, 07:49:46 to 07:54:54: 231 tests, 1 failure, gaps [255, 222] ms, "Expecting actual: 222L
  to be greater than or equal to: 250L"; the second, 07:58:32 to 08:03:16: 232 tests, 1 failure, gaps
  [235, 217] ms. Neither is a record. Its bound assumes the second retry waits 400 ms with up to
  100 ms of jitter, as `ARCHITECTURE.md` 6.4 and `ReconcilerBank` said. But Spring scales the jitter
  by the multiplier and never goes below the base delay: Spring Framework 7.1.0's
  `ExponentialBackOff(200, 2)` with jitter 100, sampled 100,000 times in each of two scratch
  programs, gave a first wait of 200 to 299 ms and a second of 200 to 599 ms, evenly over 50 ms bins
  (12,552 of 100,000 under 250 ms). So the test failed whenever the second wait fell under 250 ms,
  about one run in eight, and passed in every earlier run by chance; M5 changed nothing it covers.
  The two sentences are corrected, and, as M4's second review did with `ReviewLayerTwoRefundTests`,
  the bound is changed in the working tree to 190 ms (the base delay less the clock's grain), with a
  comment; the file stayed untracked, like the other three, until M5's review committed all four
  ("Third review of M3").
- At the end of a test run, a show still waiting for an open payment (no reconciler runs in the
  tests) went on asking the database while the run closed it, and logged "the end-of-show check
  failed" (07:57). The end's wait for payments now stops when the engine stops (`abandon`), as its
  other waits did; and the API test that left a payment open settles it first.
- Not done in M5, left to M8b: sizing the bank connector's threads (Tomcat's defaults, 200), and
  turning on virtual threads for the API's connector (`ARCHITECTURE.md` Section 9).
- For M6 (the Worker and the Durable Object): every request to the engine needs `X-Engine-Api: 1`
  (else `503 engine_restarting`, `Retry-After: 10`); `POST /shows` needs `X-Visitor` matching
  `[A-Za-z0-9_-]{8,128}` (a hex or base64url hash fits); an idempotency key may be a structured-field
  string (its quotes are taken off) of `[A-Za-z0-9_.:-]`, at most 64 characters. The engine report's
  `shows[].visitor` is that hash, `runningForMs` wall time; `stats` is what `/engine/stats` copies.
  The Worker never routes `/api/v1/test/**`. `play.mjs` sends `Origin` (its base URL's) on `POST`s,
  and `X-Visitor`/`X-Engine-Api`, which the Worker's allowlist drops.
- For M10 and M11 (the game): `/state` has `you.suggestedSeatId` (while choosing) and `you.outcome`;
  the shapes of `you.hold`, `you.payment` and `you.ticket`, `phase: "ended"` before the result, and an
  ended show's state answering `410` when its check failed, are in `ARCHITECTURE.md` Section 5, "As
  built in M5". `shared/state.example.json` is a real answer of the paying phase (hold and payment
  set, ticket and result null).
- For M13 (the load test): the crowd routes' payloads and rules are in Section 5, "As built in M5":
  whole rows of 24 seats, no bots, 1 in 10 first payments staged from the seed, `nextPollMs` 5,000
  while waiting; a crowd show takes a slot and ends quiet 60 s after its last poll or join.
- A crowd show's 3:00 stop and sell-out work as for the visitor (its buyers stay in the queue at 3:00
  and are done at the sell-out); none of that ran with many crowd buyers yet (one test, 4 buyers).

### Verified in M4

All from runs on 2026-12-04 (times in +08:00) on this Windows 11 machine (an 8-core, 16-thread AMD
Ryzen 7 9850X3D, 31.1 GB of memory), from Windows PowerShell 5.1 after `. .\scripts\env.ps1`, on the
JVM (Temurin 25.0.5.1+2, its default heap maximum of 7,952 MiB, G1). They describe this machine and
the JVM, not production or the native image. The tests' JVM runs virtual threads on 2 carrier
threads, as the engine does (Surefire's `argLine`; checked by `ShippedSettingsTests`, which since
M4's review also starts JVMs of its own without it). The checks were run first on the code of
70b2e86 (the `clean verify` started 03:57:51), then on the code as fixed after M4's review (started
05:07:54), then on the code as fixed after M4's second review (started 06:23:38). The results below
are the third run's unless said otherwise; where a result changed, the earlier runs' are given too.
An earlier `clean verify` (03:46:57 to 03:50:35: 200 tests, 0 failures) ran on the code before the
change to the out-of-order check ("Found in M4") and is not a record, nor is one during the second
review's fixes (06:12:52 to 06:17:14: 220 tests, 0 failures; "Second review of M4").

- `.\mvnw.cmd -B clean verify`, started 06:23:38: BUILD SUCCESS, 221 tests, 0 failures. Maven's
  "Total time: 04:10 min", 251.44 s wall clock (`Measure-Command`), finished 06:27:50; inside it,
  zonky's initdb took 3.835 s and the server start 0.444 s. No "terminating connection" line, and no
  `postgres` process left (looked at 06:27:55). The 221: M3's 167; 6 in the four untracked `Review*`
  classes of a third review of M3 ("Found in M4"); 29 new in M4 (`ShowSettingsTests` 8,
  `ShowQueueTests` 6, `WaitEstimatorTests` 5, `ShowCheckTests` 4, `SeatCountsTests` 2,
  `LiveShowTests` 1, `InProcessShowTests` 1, the paying run of `SeatModelTests` 1, and 1 more in
  `ShippedSettingsTests`); 10 from M4's review (the reviewer's three classes, 1 test each;
  `VisitorHoldTests` 3, `ShowSpeedTests` 2, `ShowEndReleaseTests` 1, and 1 more in
  `ShippedSettingsTests`); and 9 from M4's second review (the reviewer's four classes, 1 test each;
  2 more in `SeatServiceTests`, `BotsStopTests` 2, `GateChoosingTests` 1). `SeatConcurrencyTests`
  keeps its 5, now paying. Surefire's times for the slow classes: `InProcessShowTests` 36.25 s,
  `SeatConcurrencyTests` 28.89 s, `PaymentOrderTests` 24.23 s, `CallbackTests` 20.23 s,
  `SeatModelTests` 18.63 s, `PaymentFaultInjectionTests` 16.80 s, `VisitorHoldTests` 14.27 s,
  `IdempotencyTests` 12.17 s, `LiveShowTests` 7.850 s, `ReviewCapturedBeforeHoldEndTests` 5.936 s,
  `ReviewHoldAfterCaptureTests` 4.613 s, `BotsStopTests` 4.110 s, `ReviewLayerTwoRefundTests`
  4.097 s, `ReviewConductorPollingTests` 3.170 s, `ReviewTurnAfterSellOutTests` 2.836 s. The
  second run (05:07:54 to 05:12:07): 212 tests, "Total time: 04:11 min", 252.49 s, initdb 3.809 s,
  server start 0.362 s; `InProcessShowTests` 36.25 s, `PaymentFaultInjectionTests` 29.61 s,
  `SeatConcurrencyTests` 29.42 s, `PaymentOrderTests` 24.21 s, `CallbackTests` 20.23 s,
  `SeatModelTests` 19.09 s, `VisitorHoldTests` 14.29 s, `IdempotencyTests` 12.15 s, `LiveShowTests`
  7.855 s, `ReviewCapturedBeforeHoldEndTests` 5.943 s, `ReviewConductorPollingTests` 3.170 s. The
  first run (03:57:51 to 04:01:40): 202 tests, "Total time: 03:47 min", 228.31 s, initdb 3.831 s,
  server start 0.335 s; `InProcessShowTests` 36.20 s, `PaymentFaultInjectionTests` 29.94 s,
  `SeatConcurrencyTests` 29.85 s, `SeatModelTests` 20.25 s, `LiveShowTests` 7.832 s ("Found in M4"
  has a note on these times).
- The shuffle (`ShowQueueTests`): master seed 20261204, fixed in the test and printed; 10,000 shows,
  each a waiting room of 361 (the visitor in first, then 360 bots) shuffled with the engine's own
  stream for the show's seed. The visitor's place: chi-squared 367.63 with 360 degrees of freedom,
  p = 0.3793 (above 0.01); each place came 10 to 47 times (expected 27.70), in all three runs. The
  p-value code matched values worked out by hand: 2 degrees of freedom, exp(-x/2) at x = 2 and 9.21;
  1 degree, 0.05 at 3.841459; 360 degrees, 0.01 within 0.001 at 425.35 (the 1% point by the
  Wilson-Hilferty approximation).
- Admission order equals queue order (`ShowQueueTests`): 600 admissions from a waiting room of 361
  and an arrival every 100 ms of show time, each the head of the queue: the i-th had sequence i and
  place i; the 12th after any admission came at least 1 s of show time later. The gate held back at
  40 choosing, and with 3 free seats for 3 choosing, and admitted with 4; with no token it waited
  until 84 ms later. A buyer could not get a second place, before or after being admitted. Since
  M4's second review the same holds after the gate has waited (`ReviewGateRateTests`: after 2 s
  waiting for seats, admissions at 5,000, 5,084, 5,167, 5,250 ms and so on, at most 12 in any
  second).
- A fast-forward keeps the order (`ShowQueueTests`): the same queue run by a conductor that waits
  for the next token or arrival on a show clock moved by hand, once at speed 1 and once at 8 from
  its first second: 360 admissions each, the same buyers in the same order, with the same places,
  sequences and show times (the last at 32,917 ms); 33,000 ms of wall time against 7,625 ms, in all
  three runs (the third with the second review's tokens, which admit at the same times in a gate
  that never waits).
- Estimates (`WaitEstimatorTests`): at the doors, 183 ahead: 15,250 ms (`gate_rate`); before 2 s of
  history, the gate's rate still (12 ahead: 1,000 ms); 20 admissions in the first 4 s: 5 a second,
  50 ahead: 10,000 ms (`measured`); 6 a second for 20 s, then 2 a second for 10 s: 2 a second, 10
  ahead: 5,000 ms; no admission in the window: no estimate, basis `none` (first in line too); first
  in line otherwise: 0.
- A rate of 0 in a running show (`LiveShowTests`, real time; one seat, 30 bots arriving in the 3 s
  after the doors, which open at 0.5 s; an estimate window of 1 s): the visitor, alone in the
  waiting room, had place 1 and a first estimate of 0 (`gate_rate`), was admitted at the doors and
  held the seat; no bot was admitted. The 19 bots that arrived over 1.1 s after the doors opened
  were written with `estimate_basis = 'none'` and no `first_estimate_ms`; the 6 that arrived 0.3 to
  0.8 s after with `measured` (19 and 6 in all three runs). The result's `noEstimate` was 19, the
  buyers so marked, in the second and third runs (the first run's: 0, when it counted admitted buyers
  only; "Review of M4"). The
  visitor then paid (`202`, staged) and retried (`201`): result `sold_out`, sold 1,
  `outOfOrderAdmissions` 0, `checkComplete` true; all 30 bots' outcome `sold_out`; a skip after the
  end was refused with `show_ended`.
- The seeded in-process show (`InProcessShowTests`, seed 81273, the shipped settings, real time, the
  reconciler and the callback sender running as in the engine, the visitor driven by the test): the
  visitor got place 178 at the doors (first estimate 14,750 ms, `gate_rate`), skipped the wait at
  4,002 ms of show time with 165 ahead, saw their turn at 18,636 ms, held seat 58 (row C, seat 10,
  Front centre) with the suggested seat's fallback, and paid: `202 {reason: "bank_timeout", staged:
  true}`; the retry with the same key: `201` with `chargeCount: 1`, `recoveredFromTimeout: true`,
  `settledBy: "retry"`, `retryFoundCharge: true`. The result:

  ```
  {"endReason":"sold_out","seats":432,"sold":432,"durationWallMs":33136,"durationShowMs":45942,
   "secondTicketsRefused":0,"seatLedgerMismatches":0,"chargedTwice":0,
   "chargesWithoutTicketOrRefund":0,"ticketsWithoutOneCharge":0,"refunds":0,"triedTakenSeats":47,
   "races":0,"paymentsRetried":46,"outOfOrderAdmissions":0,
   "yourWait":{"estimateMs":14750,"actualMs":15633,"skipped":true},
   "estimateError":{"buyers":12,"medianAbsMs":13,"p90AbsMs":15,
    "fastForwarded":{"buyers":423,"medianAbsMs":901,"p90AbsMs":987},"noEstimate":0},
   "checkComplete":true}
  ```

  The places read back in `admission_seq` order rose; `show_results` held the result and the show
  was `ENDED`. Bots' failed attempts at held seats: 6; at the visitor's seat: 0. Wall time from
  creating the show to the checked result: 36,217 ms; peak heap in use 186 MiB (1,758 samples, every
  20 ms; the whole test JVM, with the suite's other Spring contexts and their tests' garbage), peak
  committed 216 MiB, 2 collections taking 4 ms. The second run (after M4's review): the same
  visitor's path but for the skip at 4,001 ms and the turn at 18,587 ms, the same checks (all 0, sold
  432, `sold_out`), `durationWallMs` 33,081, `durationShowMs` 45,836, `triedTakenSeats` 45, `races`
  0, `paymentsRetried` 46, estimate errors 12 buyers (median 25 ms, 90th percentile 26 ms) and
  fast-forwarded 423 (833 ms and 863 ms), the visitor's wait 14,750 ms said and 15,573 ms taken;
  36,174 ms from creating the show to the checked result, and a peak heap in use of 182 MiB (peak
  committed 208 MiB, 2 collections taking 4 ms). The first run: the same visitor's path (the skip at
  4,000 ms, the turn at 18,626 ms) and checks (all 0, sold 432, `sold_out`), `durationWallMs`
  33,052, `durationShowMs` 45,846, `triedTakenSeats` 52, `races` 0, `paymentsRetried` 46, estimate
  errors 12 buyers (median 23 ms, 90th percentile 24 ms) and fast-forwarded 424 (874 ms and 903 ms),
  the visitor's wait 14,750 ms said and 15,619 ms taken; 36,138 ms from creating the show to the
  checked result, and a peak heap in use of 185 MiB. Run alone on that code, 04:01:57 to 04:02:45
  (`.\mvnw.cmd -B -o -pl engine test "-Dtest=InProcessShowTests"`, one Spring context): the same
  visitor's path and checks (all 0, sold 432, `sold_out`), `durationWallMs` 33,085, `durationShowMs`
  46,034, `triedTakenSeats` 51, `races` 0, `paymentsRetried` 46, estimate errors 12 buyers (median
  20 ms, 90th percentile 21 ms) and fast-forwarded 424 (1,048 ms and 1,077 ms), the visitor's wait
  14,750 ms said and 15,794 ms taken; 36,202 ms from creating the show to the checked result; peak
  heap in use 85 MiB, peak committed 100 MiB, maximum 7,952 MiB, 12 collections taking 26 ms. The
  heap in use includes garbage not yet collected, so it says what G1 with a large heap used here,
  not what a 1 GiB container needs (M8b).
- The concurrency test, its buyers paying through `PaymentService` (`SeatConcurrencyTests`): every
  seed's captured payments equal its tickets, and its seat and money counts are all 0.

  | Seed | races | triedTakenSeats | sold = captured payments = tickets | charges | refunds | cancelled payments | chargedTwice | chargesWithoutTicketOrRefund | ticketsWithoutOneCharge | paymentsRetried | crowd ms |
  |---|---|---|---|---|---|---|---|---|---|---|---|
  | 1 | 7216 | 2029 | 90 | 159 | 69 | 2 | 0 | 0 | 0 | 18 | 5852 |
  | 2 | 7097 | 2296 | 89 | 154 | 65 | 5 | 0 | 0 | 0 | 19 | 4965 |
  | 3 | 7149 | 2116 | 90 | 180 | 90 | 2 | 0 | 0 | 0 | 27 | 5553 |
  | 4 | 6944 | 2114 | 94 | 183 | 89 | 4 | 0 | 0 | 0 | 16 | 5687 |
  | 5 | 7096 | 2123 | 88 | 175 | 87 | 4 | 0 | 0 | 0 | 27 | 5519 |

  Seed 1, for example: 592 first pay requests (38 staged, 31 with the answer lost, 11 dropped), 18
  retries with the same key after a `202`, 1 payment left open after one for the callbacks and the
  reconciler, 62 replays of a final answer, each the stored answer. Refunds are many because holds
  last 200 ms of show time: under 5,000 threads and a pool of 10 connections, a hold often runs out,
  and is swept or taken, while its payment is on its way. The callbacks and the reconciler settled
  what was left in 1 round of the drain for each seed (the first run: 0 or 1). The earlier runs'
  tables had the same zeros, with 91, 89, 87, 91 and 94 sold for seeds 1 to 5 (the second) and 83,
  93, 84, 95 and 92 (the first). This run's `triedTakenSeats` (2,029 to 2,296) is lower than the
  second run's (2,304 to 2,755) and its `races` (6,944 to 7,216) higher (6,527 to 7,060); each
  successful hold now runs one more statement, the ticket look, in its transaction, which keeps the
  seat's row lock a little longer, so more attempts read the seat free and then lose it (a race)
  rather than read it taken. That is a likely reason, not a measured one. The broken path's crowd of
  seed 1 (`CheckerMustFailTests`), whose seat plans the change keeps: `sold=4161
  seatLedgerMismatches=4061 seatsWithTwoTickets=100` (the first two runs: 4161, 4063, 100; M3's
  record: 4161, 4064, 100); its booking is the broken path's own, which the second review did not
  change, and its threads race too.
- The model test (`SeatModelTests`), whose model since M4's second review gives a buyer who has a
  ticket no hold (`already_holding`), as the seat service does: the seat-only run, master seed
  -239528189299050051, 1,000 sequences and 30,000 steps, each matching (the earlier runs' master
  seeds: -2814086430918218358 and -6394909252144914721). The paying run, master seed
  7479728526232239584: 300 sequences of 30 steps, one at a time; every step matched the model (the
  answer, the seats, the stream, the tickets, every payment's row, the bank's rows and its events),
  and after the jobs settled what was left each sequence's money and seat checks were clean and its
  captured payments equalled its tickets. Steps: 1,770 pay, 589 retry, 892 callback, 884
  reconcile, 1,980 hold, 561 extend, 571 release, 1,026 time, 553 sweep, 174 best seat; 16,642 ms.
  (The second run's: master seed 5714871545589423176; 1,747 pay, 577 retry, 884 callback, 880
  reconcile, 1,972 hold, 549 extend, 567 release, 1,102 time, 540 sweep and 182 best seat steps;
  17,137 ms. The first run's: master seed 835784098670120094; 1,750 pay, 580 retry, 867 callback
  and 957 reconcile steps; 18,127 ms.) One sequence printed with `-Dseatrush.seed=12345`
  (03:38, before the first run's last changes, none of them in the seat or payment code, nor are
  the first review's): among its steps a pay whose answer was lost (`202 bank_timeout`), a second key
  for the same hold that took that payment (`202` again), the bank's charge event delivered
  (recorded), and a retry with one of those keys answering `201` with `settledBy: "callback"` and
  `recoveredFromTimeout: true`. Printed again on the final code (06:30:20 to 06:30:33; `.\mvnw.cmd
  -B -o -pl engine test "-Dtest=SeatModelTests" "-Dseatrush.seed=12345"`, after the second review
  changed the seat service): those steps again (12, 16, 18 and 21 of the paying sequence), every
  step matching, and at step 25 a hold by the buyer who had had a ticket since step 21 answering
  `AlreadyHolding`; the seat-only sequence of that seed has two such holds (steps 25 and 29).
- The checks can fail (`ShowCheckTests`, buyer rows planted past the queue's code): admitted in the
  order of places 1, 3, 2, 4: 1 admitted after a later place; place 1 never admitted while 2, 3 and
  4 were: 1 passed over; the visitor admitted after the bots stopped, behind bots that left: 0, and
  2 had the visitor been admitted before the stop. Estimate errors of 100 to 500 ms: median 300,
  90th percentile 500; fast-forwarded errors of 1,000 and 3,000 ms: median 1,000, 90th percentile
  3,000; two buyers without an estimate, one admitted and one never admitted: `noEstimate` 2 (since
  M4's review; before, one admitted buyer without an estimate was counted, apart from the errors).
- `SeatCountsTests`: a hold run out but not swept counted as free (counts 4 free, 0 held, 1 sold;
  first in the snapshot); at a show's end the release freed seats 1 and 3 and left seat 2, whose
  payment was `UNKNOWN`, with the two changes in the stream. `ShowSettingsTests`: the file's numbers
  are the design's (432 seats, 3,000 bots, 360 waiting, 12 a second, 40 choosing, 8 times, 2:00
  turns and holds, 10 extensions, 3 minutes away, 48 coins, 1 to 4 s, 8 in 100, 4 s and 6 s); the
  earlier constants equal it; the jar's copy is the repository's file; an unknown field, a missing
  one, 12.5 for a whole number, a late answer before the read timeout and a speed of 4 were each
  refused. The statement check found 9 statements that use `:now` (M3's 7, the gate's counts and the
  bots' snapshot) and no violation; the review's two new statements (`HOLD_STANDING`,
  `NO_ESTIMATE`) do not use it, nor do the second review's two (`HAS_TICKET`,
  `HOLDS_OR_HAS_TICKET`).
- Mutation runs (copies of `engine/` and `shared/` in the scratchpad, one change each, run with
  `-o -f <copy>\engine\pom.xml` from the repository root and the repository's embedded PostgreSQL
  folder), on the first run's code; not run again after either review: the first review's changes
  are not in the gate's order, the estimator or the reconciler, and the second review's change to the
  gate is in its tokens and its count of buyers choosing, not in which buyer it lets in (each of the
  second review's fixes has instead a test that fails on the code before it, "Second review of M4"):
  1. The gate letting the second buyer in the queue in before the head (03:52:32 to 03:53:25, on the
     code of the earlier record): `ShowQueueTests` failed twice (expected place 1, was 2), but
     `InProcessShowTests` passed, `outOfOrderAdmissions` 0 ("Found in M4"). On the final code
     (03:56:45 to 03:57:38), `InProcessShowTests` failed as well: `outOfOrderAdmissions` was 1, and
     the engine logged "0 buyers admitted after someone with a later place, 1 passed over".
  2. A rate of 0 giving the gate's rate (03:54:17 to 03:54:37): `WaitEstimatorTests` (expected
     `NONE`, was `GATE_RATE`) and `LiveShowTests` (expected `none`, was `gate_rate`) failed.
  3. The reconciler voiding a key the bank never saw once it is 20 s old instead of 30 s (03:54:42
     to 03:55:00): the paying model run failed at sequence seed -221919376209750682, step 29: the
     model had two payments `UNKNOWN`, the engine had voided and cancelled them.
- PostgreSQL logged 2,425 `ERROR:` lines in the third run, all from tests at work: 2,341
  `seats_one_hold_per_buyer`, 77 `tickets_one_per_payment`, 3 `tickets_one_per_buyer` (2 while
  `ReviewLayerTwoRefundTests` ran and 1 while `SeatServiceTests` did: the tests that plant a second
  hold for a buyer who has a ticket), 1 `tickets_one_per_seat`, the planted deadlock,
  `BuyerRowLockTests`' `NOWAIT` refusal, and 1 `payments_one_live_per_hold` from the untracked
  `ReviewTwoKeysInsertRaceTests`. The second run: 3,066 (2,643, 363 `tickets_one_per_buyer`, 56
  `tickets_one_per_payment`, and the same four single lines), whose note put the 363 down to the
  paying model's sales for buyers who already had a ticket; such buyers now get no hold. The first
  run: 3,172 (2,707, 387, 74, and the same four single lines); M3's: 295 `tickets_one_per_buyer` and
  59 `tickets_one_per_payment`.
- M3's fault-injection run, in the same `clean verify`: master seed 6972512634070700754; charges
  984, tickets 959, refunds 25, `chargedTwice=0 chargesWithoutTicketOrRefund=0
  ticketsWithoutOneCharge=0`. The second run's: master seed 3797616774056246786; charges 988,
  tickets 965, refunds 23; the first run's: master seed -7067540221602879958; charges 985, tickets
  962, refunds 23; the same zeros in each.

### Review of M4 (2026-12-04): each problem reproduced, then fixed or recorded

The review re-ran every check from 04:11 to 04:14 on 4 Dec on 70b2e86 (all matched; it found no
false number here) and failed M4 on one must-fix problem, with one should-fix problem and seven
minor ones. Its three tests failed here on 70b2e86 as it reported (04:41:31 to 04:41:53: 3 tests, 3
failures). `ReviewCapturedBeforeHoldEndTests` and `ReviewConductorPollingTests` are valid and kept
as written; `ReviewVisitorBeforeAdmissionWriteTests` is kept, changed so that a fix can pass it
(item 3). Every "before" below was run on the code of 70b2e86 with the new and changed tests added
(05:02:41 to 05:03:34: 18 tests, 9 failures, each one expected; `ShowCheckTests` as committed,
since its new version calls the fix's code), every "after" on the fixed code (05:00:53 to 05:01:43:
those tests and `ShowCheckTests`, 22 tests, 0 failures; then the clean verify, "Verified in M4").
Copies with one change were built in the scratchpad and run with `-o -f <copy>\engine\pom.xml` from
the repository root, each with an embedded PostgreSQL folder of its own.

1. A payment captured just before the visitor's hold ran out, or after but before the sweep, left
   a visitor who had a ticket choosing a seat again (must-fix). In each look the conductor sent a
   visitor whose hold's time was up back to choosing before it looked at the payment, which the new
   turn cleared, and it looked at the payment only once a second of show time; but a hold whose
   time is up can still be sold until the sweep (`ARCHITECTURE.md` 6.4, step 3). Reproduced (04:41,
   the reviewer's test): the reconciler captured the payment at 2,600 ms of show time, the hold ran
   until 3,500 ms, and at 3,600 ms the visitor's view said `turn` (outcome null, payment null, a
   turn ending at 123,500 ms); at the end, the visitor's outcome was `turn_lost` in memory and
   `ticket` in `buyers`. The other case, in the new `VisitorHoldTests`, before (05:02): the hold's
   time up at 3,500 ms with its payment open, the visitor was choosing at 3,600 ms; the reconciler
   then captured the payment, the seat still held with the hold, and at 3,700 ms the visitor, with a
   ticket, was still choosing. Fix (`LiveShow.checkVisitorHold`, `SeatService.HOLD_STANDING`): once
   the visitor's hold's time is up, at every look, one statement reads the seat and whether a
   payment is open for the hold (one snapshot, so a sale is seen whole or not at all); the visitor
   goes back to choosing only when nothing can buy the seat with the hold any more (its seat swept,
   taken or released, or no payment open), and a seat sold with the hold makes them done with a
   ticket. While the hold has time left and its payment answered `202`, the same read runs once a
   second (it replaces the look at the payment). The look comes before the gate counts who is
   choosing. After (05:00:53 to 05:01:43, and the clean verify): the reviewer's test: at 3,600 ms
   `done`, outcome `ticket`, in memory and in `buyers`; `VisitorHoldTests`: still `paying` at 3,600
   ms, the reconciler's capture, then `done` with the ticket at 3,700 ms; with the sweep at 4,000 ms
   first, `turn` at 4,300 ms (a new turn ending at 124,050 ms), seat 1 free, and the reconciler then
   refunded the payment, no ticket; a hold without a payment: `turn` at 3,550 ms with seat 1 still
   held (not yet swept), as before. `ARCHITECTURE.md` 6.1 ("The visitor's hold"), 6.3 and 6.4 say
   so.
2. The conductor read the seat counts about once a millisecond of show time while the gate waited
   for seats (should-fix). When the gate had a token and room under the choosing cap, but the free
   seats did not outnumber the buyers choosing, the next look came 1 ms later, and each look read
   the counts. Reproduced (04:41, the reviewer's test: one seat, one buyer choosing, one waiting):
   1,578 reads in 2,001 ms of show time (788 a second; one look every 50 ms would be 40); before
   (05:02): 1,572 (785 a second). Fix (`LiveShow.nextLook`): a token the gate already has, which the
   look did not use, means the gate waits for seats, and the next look comes a tick later (or at
   the next arrival). After (05:01, and the clean verify): 39 reads in 2,001 ms (19 a second). A
   whole seeded show measured as the review did (seed 81273, the visitor not skipping; a temporary
   test in a scratch copy, not kept, 05:13:00 to 05:14:05): 819 reads, 11 or 12 a second of show
   time for seconds 3 to 38, then 31 to 49 a second for seconds 39 to 47, while the gate waited for
   seats and a look came at each arrival (2,640 over 60 s); the review's run of 70b2e86: 7,295, 11
   or 12 a second, then 570 to 797. The counts are still read at each of those looks: fresh counts
   keep the gate from letting in more buyers than seats. (A first measurement with the visitor's
   skip, 05:05:21 to 05:06:17, read them 832 times.)
3. The visitor could hold a seat before their admission was written (minor). `LiveShow.admit` moved
   the visitor to their turn before the write, and a hold in `turn` went ahead at once, against
   `ARCHITECTURE.md` 6.2 ("only then is the buyer let go") and `ShowStore`'s comment. Reproduced
   (04:41, the reviewer's test, the write held up by a test transaction's lock on the visitor's
   row): the hold committed while `admission_seq` was NULL; written afterwards: 2. The reviewer's
   test as written cannot pass with any fix that makes the hold wait for the write: it asked for the
   hold on the thread that kept the lock the write needs, and let the lock go only once the hold had
   returned. Changed: the hold runs on a thread of its own; while the lock is kept, the hold must
   not return within a second, and seat 2 must stay free. Before (05:02): the hold returned while
   the write waited, seat 2 held by the visitor, `admission_seq` NULL. Fix
   (`LiveShow.awaitAdmissionWritten`): the visitor's hold and pay request wait for the admission's
   write, as a bot's thread already did. After (05:01, and the clean verify): the hold waited, seat
   2 stayed free meanwhile, and `admission_seq` was 2 when the hold returned. One change for M5: a
   pay from a visitor who left the queue without being admitted is refused `not_your_turn` ("Found
   in M4").
4. `shows.speed` stayed 8 when a fast-forward ended other than at the visitor's admission (minor):
   with the visitor done in the queue at a sell-out, or with the show's end. Shown by the new
   `ShowSpeedTests`, whose store records each speed written and what the row said just before the
   show's end. Before (05:02): in both cases the speeds written were `[8]`, and the row said 8 just
   before the end. Fix: the speed is written if it changed, where it changes (the skip, the
   admission, the bots' stop, the end) and at every look. After (05:01, and the clean verify):
   `[8, 1]`, and 1 just before the end, in both.
5. `noEstimate` counted admitted buyers only (minor), against 6.2's "the number of buyers who never
   got an estimate". Reproduced (05:02, `LiveShowTests` with a new check): 19 buyers marked `none`
   in the wait log, none of them admitted, and the result's `noEstimate` 0, as in the first record's
   run. Fix: a statement of its own (`ShowCheck.NO_ESTIMATE`) counts every buyer who joined the
   queue without an estimate, admitted or not. After: 19 marked and 19 counted (05:01, and the clean
   verify); `ShowCheckTests`, with a planted buyer never admitted and without an estimate: 2.
   Section 5's note and 6.2's "as built" now say what it counts; 6.2's design words were already
   right, and D18 does not name the count.
6. `ShippedSettingsTests` could not fail on "a parallelism the JVM was started with is kept"
   (minor): Surefire starts the tests' JVM with 2, the engine's own value. Confirmed by reading; the
   engine's code was right. New check: `ParallelismProbe` runs `main`'s first step in JVMs of their
   own, started without Surefire's `argLine` and with 4 processors (`-XX:ActiveProcessorCount=4`):
   `parallelism 2 2` (the property, then the scheduler's), and `parallelism 3 3` in one started with
   3. Copies with one change (05:04:17 to 05:04:56): a `setVirtualThreadParallelism` that always
   sets 2 failed the new check (`parallelism 2 2` where 3 was asked for), and one that sets nothing
   failed it too (`parallelism null 4`); the committed test, run beside it as
   `ShippedSettingsTestsAtHead`, passed on both.
7. A note here read as if 2 carrier threads slowed the tests (minor). True: on 2 carriers
   `PaymentFaultInjectionTests` took 20.39 s and 29.94 s in M4's two clean runs, 20.38 s in the
   review's and 29.61 s in the clean verify after the fixes; on 16, M3's three runs took 29.10,
   20.23 and 22.12 s. The note now says it is run-to-run spread, and where the longer build comes
   from ("Found in M4").
8. The out-of-order check's assumption and M5's `leave` (minor, for M5). Not reproducible in M4:
   only `stopBots` takes buyers out of the queue without an admission (a bot leaves only after its
   admission), so the assumption holds; no code changed. Recorded for M5 in `ARCHITECTURE.md` 6.6
   and "Found in M4", with the two ways to keep it true.
9. A seat could stay held after its show had ended (minor): the end released the open holds before
   it waited for payments, skipping holds with a payment open, and nothing freed the seat of such a
   payment that was then cancelled. Shown by the new `ShowEndReleaseTests` (a payment the bank never
   saw, planted as a `202 bank_error` leaves it, voided by the reconciler during the end's wait).
   Before (05:02): seat 1 held after the first release, the payment `CANCELLED`, and seat 1 still
   held after the end. Fix: the end releases again once its payments are settled. After (05:01, and
   the clean verify): free.

### Second review of M4 (2026-12-04): each problem reproduced, then fixed

The review re-ran every check from 05:23 to 05:27 on 4 Dec on 076b551 (all matched; it found no
false number here) and failed M4 on one must-fix problem, with one should-fix problem and three
minor ones, the last found by reading. Its four tests failed here on 076b551 as it reported
(05:44:59 to 05:45:29: 4 tests, 4 failures); they are valid and kept as written. Every "before"
below was run on the code of 076b551 with the new and changed tests added (the fixes stashed:
06:11:10 to 06:11:42, then 06:21:37 to 06:22:12 for `BotsStopTests` as finally written and
`GateChoosingTests`), every "after" on the fixed code (06:09:43 to 06:10:48, before item 6's fix,
and 06:21:05 to 06:21:24 for `BotsStopTests`; then the clean verify on the final code, "Verified in
M4"). A clean verify between the two (06:12:52 to 06:17:14: 220 tests, 0 failures) ran before item
6's fix and is not a record.

1. A visitor whose payment a callback or the reconciler had captured could hold a second seat, and
   a payment for it was charged, then refunded (must-fix). `LiveShow.hold` passes a visitor in
   `held` or `paying` to the seat service, whose `already_holding` came only from
   `seats_one_hold_per_buyer`, an index of held seats; once a capture had sold the seat, the index
   no longer covered it, and the conductor learns of such a capture at its next look (once a second
   of show time while the hold has time left). Reproduced (05:44, the reviewer's test): the
   reconciler settled the payment at 600 ms; the visitor's hold of seat 2 at 600 ms answered `Held`,
   seat 2 `HELD`; a payment for it answered `409 payment_refunded` (refund `refunded`); the visitor's
   tickets 1, charges at the bank 2, refunds 1. Fix (`SeatService.hold`): a buyer who has a ticket
   holds no seat (`already_holding`). The ticket is looked for in the hold's own transaction, after
   its update, and the hold is rolled back if there is one; when the update takes no seat, the
   statement that looks for the buyer's held seat looks for a ticket too. Looked for before the
   update, a sale that commits in between would be missed; after it, the update has met the buyer's
   held seat in the index (and failed) or waited there for the transaction changing it, a sale
   included, so the look, a later statement under Read Committed, sees the ticket. In the seat
   service rather than the show: one transaction, no window, every caller (a check in the show would
   read the hold, then hold, and a capture could land between). New in `SeatServiceTests`: a buyer
   with a ticket asks for a free seat (with the fallback or not), a seat another buyer holds, and the
   seat they bought; and a sale held open in a test transaction while the hold waits for it in the
   index. Before (06:11): `Held` (seat 6, and seat 2). After (06:09, and the clean verify):
   `AlreadyHolding` in each case, seat 2 `FREE`, nothing counted. The reviewer's test after (06:10):
   `AlreadyHolding`, seat 2 `FREE`, 1 charge at the bank, 0 refunds. The model test's model
   (`SeatModel`) has the rule; on the code before, both runs failed at a named seed for a buyer who
   had a ticket (the seat-only run at -6148643138601895326, step 20: the model `AlreadyHolding`, the
   engine `SeatTaken`; the paying run at 8142075268126249238, step 29: the model `AlreadyHolding`, the
   engine `Held`). Two tests held a second seat for a buyer with a ticket to reach layer 2's
   `tickets_one_per_buyer`, M2's `SeatServiceTests.aBuyerGetsOneTicket` and the third M3 review's
   untracked `ReviewLayerTwoRefundTests`; both now plant that hold in the seat row, past the seat
   service, as a failure of the new check would leave it, and pass before and after.
   `ARCHITECTURE.md` 6.1, 6.3, 6.5 and Section 5 say so.
2. After the bots stopped at a sell-out, a visitor sent back to choosing was never done
   (should-fix). `stopBots` passes over a buyer whose request is running; a visitor whose pay
   request then answered `hold_expired`, or whose hold the conductor found gone, got a new turn in a
   sold-out hall, and the show stayed open, keeping its slot (D15), until their next hold or the
   turn's end. Reproduced (05:45, the reviewer's test): sold out at 1,750 ms; the visitor's pay
   request then answered `409 hold_expired`; the visitor at 1,750 ms `turn` (ending at 121,750 ms),
   at 4,750 ms still `turn`, outcome null, the show not ended. Fix (`LiveShow.applyStop`,
   `backToChoosing`): the stop applies to a buyer it passed over once nothing of theirs is running;
   each request ends with it, and so does every way back to choosing, so once every seat is sold the
   visitor is done (`sold_out`) instead. After (06:10, and the clean verify): `done` at 1,750 ms,
   outcome `sold_out`, the show ended.
3. The gate could let in one buyer more than there were free seats (minor). The conductor read the
   counts, then compared their free seats with the buyers choosing at the comparison; a hold that
   committed between the two had taken a seat the counts still had free, and its buyer had left the
   buyers choosing. Reproduced (05:45, the reviewer's test, the visitor's hold run just after the
   count read): counts free 1, the hold committed, and at 800 ms the bot's row had `admission_seq` 2
   with no seat free. Fix (`LiveShow.admit`): the buyers choosing are counted just before the read
   (or at the comparison, if more by then). After (06:10, and the clean verify): `admission_seq`
   null. Found while fixing, the other way round: a release frees its seat when it commits, but its
   buyer is back to choosing only once it has returned to the show. The new `GateChoosingTests` holds
   a release up just after its commit. Before (06:11, and 06:21): at 1,000 ms the visitor `held`, the
   bot admitted (`admission_seq` 2) for the seat the release freed. Fix: a release that is running
   counts its buyer as choosing (`LiveShow.releasing`). After (06:09, and the clean verify):
   `admission_seq` null, and still null at 1,300 ms with the visitor choosing the one seat.
   `ARCHITECTURE.md` 6.2.
4. After a wait, the gate let 13 in within 999 ms of show time (minor). The bucket held one token
   plus a millisecond's worth, full after any wait, so a conductor looking whenever the next token
   was due admitted 83 ms apart three times running. Reproduced (05:44, the reviewer's test, no
   database): admissions at 5,000, 5,083, 5,166, 5,249, 5,333 ... 5,999 and 6,083 ms: 13 in one
   second. Fix (`ShowQueue`): the tokens are a due time kept exactly, in units of 1/12 ms; an
   admission less than a millisecond after its token's due time carries that rounding, a later one
   does not. After (06:10, and the clean verify): 5,000, 5,084, 5,167, 5,250, 5,334 ... 6,000 and
   6,084 ms: at most 12. `ShowQueueTests` printed the same numbers as before (600 admissions; the
   fast-forward's 360, the last at 32,917 ms): a gate that never waits admits at the same times
   either way. A conductor that wakes a millisecond or more late now carries none of that lateness,
   where the bucket carried up to a millisecond's worth (`ARCHITECTURE.md` 6.2).
5. A bot whose hold ran across the 3:00 stop and failed stayed choosing after its thread had ended
   (minor; found by reading, not run by the review). Reproduced by the new `BotsStopTests` (the bot's
   hold held up before it reaches the database, across the stop, while the visitor holds the seat
   it asked for). Before (06:11, and 06:21): at the stop the bot `turn`; once its hold answered, the
   bot still `turn`, outcome null, and the gate's buyers choosing 1. Fix: as item 2; a bot left
   choosing after the stop is done (`stopped`) when its hold returns. After (06:21, and the clean
   verify): `done`, outcome `stopped`, buyers choosing 0, and `stopped` written at the end (it would
   have become `turn_lost` once the bot's turn ran out).
6. Found while fixing: after the 3:00 stop, a sale of the last seat left a queued visitor waiting
   until the show's 30-minute ceiling. The visitor stays in the queue after the 3:00 stop; a
   payment still running then (or a hold the stop passed over) can sell the last seat, and the gate,
   with no seat free, never admitted the visitor again. A second test in `BotsStopTests`: two seats,
   the bots first and second, one buyer choosing at a time; the first bot buys a seat, the second's
   hold of the other is held up across the stop, then it buys that seat. Before (06:21): every seat
   sold; at 3,000 ms the visitor still `queue`, outcome null, the show not ended. Fix
   (`LiveShow.soldOut`): once the counts show every seat sold after the bots stopped, the visitor,
   queued or choosing, is done (`sold_out`), as at a sell-out. After (06:21, and the clean verify):
   the engine logged "every seat sold at 2550 ms of show time, after the bots stopped"; the visitor
   `done`, `sold_out`, at 3,000 ms; the show ended (`time_cap`, 2 sold). `ARCHITECTURE.md` 6.1.

### Third review of M4 (2026-12-04, recorded 2026-12-06): passed; its three minor problems reproduced, then fixed

An independent review of M4 on a4ec44c (the second review's fixes) passed it on 4 Dec and found no
false number here. Its clean verify ran from 06:33:48 to 06:38:03 (221 tests, 0 failures). It
reported three minor problems, which no session recorded until this one; they are closed here,
before M7's first public push. The review's probe files are under `.tools/m4-review-probe/`
(untracked).

1. Minor: sentences about the conductor's timing were not quite true. This file's M4 Status entry
   ("a seat snapshot up to 1 s (of show time) old"), `ARCHITECTURE.md` Section 8 ("read by the
   conductor at most 1 s of show time apart"), 6.1 ("at least every 50 ms of show time"), 6.2
   ("every 50 ms of show time") and the Javadoc of `LiveShow.TICK_MS` ("at most this many ms of
   show time apart"). A look's own work takes wall time, and the next look comes a tick after the
   last one began, so looks can be further apart, most of all while the visitor fast-forwards. The
   review's probe (a copy of `LiveShow` with counters) on the seeded show, twice: the bots read
   snapshots up to 1,046 and 1,040 ms old, read by the conductor up to 1,048 and 1,046 ms apart; in
   the second run, 2,313 looks, 103 of them more than 50 ms after the last, at most 51 ms apart at
   speed 1 and 212 ms at speed 8. No guarantee rests on the stricter bounds (`ShowQueue`,
   `LiveShow.admit`): the gate admits at most one buyer a look and carries no late look's lateness
   (since M4's second review), so a late look can only slow it.
2. Minor: no test of turns or of the bots' plans. No test made a turn run out (`turn_lost`, and the
   next buyer let in), moved a turn's end by an extension, reached the extensions' cap, or was
   refused `not_in_queue` or `not_your_turn` in-process; no test named `BotPlan` (the seeded show
   uses its plans, but no test checks them). The review's probe of turns found the code right: the
   visitor `done`, `turn_lost`, when looked at 1,600 ms, and the next buyer admitted at 1,500 ms.
3. Minor: no test failed without the gate's carry (`ShowQueue`: an admission less than a
   millisecond after its token's due time moves the next token on from that due time). With the
   next token moved on from the admission instead (`tokenDue = now + TOKEN`), the review's run
   passed all 12 gate tests: admissions came 84 ms apart, 11.9 a second (`ReviewGateRateTests`
   printed 5,000, 5,084, 5,168 ...), and the fast-forward test admitted 358 buyers, the last at
   32,988 ms, where the code admits 360, the last at 32,917 ms: it compares the two speeds with each
   other, not with the rate. The other tests bound the rate from above only.

Found on 308015a (today's HEAD; all times +08:00, on this machine; scratch copies of the engine made
by `.tools/cu1-m4-copy.mjs`, the working tree untouched; logs `.tools/cu1-m4-*`, UTF-16):

1. The review's probe, adapted to today's code (the same counters, and from the second run the seat
   counts' reads too), on the seeded show (`InProcessShowTests`) three times (17:58:39, 18:00:39
   and 18:01:31; each sold out, every check 0): the snapshot read at most 1,047, 1,057 and 1,063 ms
   apart; the bots' reads of it at most 1,006, 1,026 and 1,007 ms old at speed 1, 1,015, 1,011 and
   1,027 ms at speed 8; 2,306, 2,306 and 2,310 looks, of which 46, 49 and 49 at speed 1 and 55, 55
   and 57 at speed 8 came more than 50 ms after the last; the largest gap 51, 52 and 51 ms at speed
   1, 217, 203 and 199 ms at speed 8. Found here too, by the same probe: "at least every 250 ms of
   show time", said of the seat counts (`ARCHITECTURE.md` 6.2 and 6.6, and the Javadoc of
   `LiveShow.COUNTS_EVERY_MS`), was untrue as well: in the second and third runs (828 and 825
   reads) they were read at most 86 and 85 ms apart at speed 1, but 203 and 263 ms apart at speed 8.
2. `ApiContractTests` (M5) covers part of it, over HTTP: a hold and a turn extension before the
   doors open (`not_your_turn`), a skip during the turn (`not_in_queue`) and the cap of the shipped
   10 turn extensions (`no_extensions_left`); `CrowdRoutesTests` a crowd buyer's `leave`
   (`not_your_turn`) and skip (`not_in_queue`). Still untested on HEAD: a turn that runs out
   (`turn_lost`, and the next buyer let in), an extension moving the turn's end, a turn extension
   while holding a seat, a payment before the buyer's admission, and `BotPlan` (`git grep BotPlan
   308015a -- engine/src/test`: nothing).
3. With the same break in a copy of the code (18:04:04 to 18:04:12), HEAD's 12 gate tests passed
   with the review's numbers (admissions after a wait at 5,000, 5,084, 5,168 ... ms; the
   fast-forward test's 358, the last at 32,988 ms).

Fixed:

1. Each sentence now says what the code does, with the measured numbers: `ARCHITECTURE.md` 6.1 (the
   next look comes a tick after the last began, or sooner for a token or an arrival; the looks'
   gaps above; and why no guarantee rests on them), 6.2 (the counts are read whenever the gate may
   admit, otherwise at the first look 250 ms or more after their last read; "a tick apart" for
   "every 50 ms"), 6.5 and Section 8 (the snapshot about 1 s old, read at the first look 1 s or
   more after the last; the ages above), 6.6 (the end of the sale can be up to 250 ms and a look's
   gap late), and 6.1's note on the payment look ("about a second", for "up to a second"); the
   Javadoc of `LiveShow.TICK_MS` and `COUNTS_EVERY_MS`, of `ShowSettings.Bots`' `snapshotEveryMs`,
   two in `Bot`, `SeatService.FREE_SEATS` and `ReviewHoldAfterCaptureTests`' window; this file's M4
   Status entry. The code did not change. A search of every tracked file after the clean verify
   below found three more, changed then: `ReviewConductorPollingTests` quoted the old sentences as
   what `ARCHITECTURE.md` says (now "then said", and marked corrected) and called its looks "one
   every 50 ms" ("at most one per 50 ms"); a comment in `ApiContractTests` ("at least every 250
   ms"); and Appendix A's copy, "Bots see the seat map up to a second late" ("about a second").
   Comments only; the two test classes ran again in the tree on the final text (18:24:51 to
   18:25:21, offline): 7 tests, 0 failures. (Added after M6's sixth review, which also covered
   these changes: 6.1's look sentence and `TICK_MS`'s Javadoc still left out two things, a crowd
   buyer waiting to be placed, who wakes the conductor at once, and an end asked for, which ends the
   show with no further look; see "Sixth review of M6", item 2, corrected since.)
2. `TurnTests` (new; one seat and one bot that never buys, on a wall clock moved by hand): a turn
   that runs out makes the visitor done, `turn_lost`, at the end (still `turn` at 1,450 ms, `done`
   by 1,600 ms) and lets the next buyer in (the bot's `admission_seq` 2, admitted at 1,500 ms), and
   `turn_lost` is the visitor's outcome in `buyers`; each extension adds a turn's length to the
   turn's end (2,500 ms, then 3,500 ms), the third is refused `no_extensions_left`, and the turn
   runs to its new end and no further; a turn extension while holding a seat is `not_your_turn`
   (2 extensions still left), and so is a payment from the queue (place 2), answered at once on a
   thread of its own. `BotPlanTests` (new; no database; seeds 1, 81273 and -4005695991290365209):
   the same seed gives the same plans and another seed other ones (fewer than 30 of 3,000 think
   times alike); every plan within the shipped settings (the first 360 in the waiting room, the
   others arriving from 1 ms to 60 s after the doors, think 1 to 4 s, retry 1 to 3 s, seat choice in
   [0, 1)); the draws spread as the settings say (each 6 s tenth of the arrivals 200 to 330 of the
   2,640, mean think 2,430 to 2,570 ms, mean retry 1,950 to 2,050 ms, mean seat choice 0.47 to
   0.53, 180 to 300 staged); and each plan from its own stream (with nobody in the waiting room, the
   bots after the first 360 have the same plans; with 400 bots, the first 400 are the same). Printed
   on the tree (18:03:06 to 18:03:24): arrivals per 6 s between 239 and 296, mean think 2,491, 2,514
   and 2,504 ms, mean retry 1,989, 1,999 and 1,991 ms, mean seat choice 0.490, 0.498 and 0.493,
   staged 249, 234 and 251.
3. `ShowQueueTests.theGateAdmitsTwelveASecondFromItsTokensDueTimes` (new; no database): a conductor
   looking whenever the next token is due, at whole milliseconds, as `LiveShow` does; the
   admissions from the doors are at exactly the doors plus k twelfths of a second, rounded up
   (3,000, 3,084, 3,167, 3,250 ...), 36 in 3 s, and after the gate waited 2 s for seats the same
   from the first admission (8,010, 8,094, 8,177 ...).

Each new test fails on a deliberately broken copy of the code (`.tools/cu1-m4-copy.mjs`: the working
tree with one edit; the named tests run offline in it; `.tools/cu1-m4-mutruns.ps1` from 18:04:04 to
18:11:03, summary `.tools/cu1-m4-mutruns.txt`):

- The gate's next token moved on from the admission (item 3): 13 tests, the new one failed
  (admissions at 3,000, 3,084, 3,168 ... 5,940 ms, where 3,000, 3,084, 3,167 ... 5,917 ms); the
  other 12 passed, as in the review.
- A turn that runs out making the visitor done as `stopped`: 2 of `TurnTests`' 3 failed ("expected
  turn_lost but was stopped"). An extension counted from now, not from the turn's end: 1 failed (the
  first extension's end 1,500 ms, where 2,500). One extension more than allowed: 1 failed (the third
  not refused). A turn extension allowed while holding a seat: 1 failed (not refused).
- A payment from the queue let through to the payment service: the test as first written hung, not
  failed. The payment waited for the buyer's admission, which never came, since show time moves only
  when the test moves it (a thread dump, `.tools/cu1-m4-pay-from-queue-threads.txt`: the test's
  thread in `LiveShow.awaitAdmissionWritten`). That run was stopped after 5 minutes by its test
  JVM's process id (18:10:26), and its embedded PostgreSQL with `pg_ctl -m fast stop` (18:10:33);
  its data folder was removed. The test now makes that payment on a thread of its own and waits 10
  s for the answer. Run again with the changed test (`.tools/cu1-m4-mutruns2.ps1`, 18:11:44 to
  18:13:40, summary `.tools/cu1-m4-mutruns2.txt`): on the tree, 3 passed; with this break, 1
  failed (a `TimeoutException` after 10 s, where `not_your_turn`), and the run ended in 28 s; the
  other four turn breaks failed as before.
- The bots' plans (item 2): all drawn in turn from the show's stream, none split: 1 of
  `BotPlanTests`' 4 failed (each plan from its own stream). Each plan's stream from its index, not
  the seed: 1 failed (another seed, the same plans; all three seeds printed the same draws). The
  arrivals over the 60 s from show time 0, not from the doors: 2 failed (bot 400 arriving before the
  doors, and the arrivals no longer spread evenly over the 60 s after them). 92 staged payments in
  100, not 8: 1 failed (2,751 staged).

All of M4's "Done when" checks again, in a clean verify of the fixed code (the working tree on
308015a, as this round commits it): `.\mvnw.cmd -B clean verify` after `. .\scripts\env.ps1`,
18:14:24.034 to 18:19:41.705: BUILD SUCCESS, 256 tests (the 248 before this round, and its 8) and
1 integration test, 0 failures (Maven's total 05:16 min); no "terminating connection" line, and no
`postgres` process left (18:20:08). Log `.tools/cu1-m4-verify-1.log`.

- The shuffle: master seed 20261204; chi-squared 367.63 with 360 degrees of freedom, p = 0.3793;
  each place 10 to 47 times (expected 27.70). Admission order: 600 admissions in place order, the
  12th after any at least 1 s of show time later. The fast-forward: 360 admissions at both speeds,
  the same buyers in the same order at the same show times, the last at 32,917 ms (33,000 ms of wall
  time against 7,625 ms). `ReviewGateRateTests`: 5,000, 5,084, 5,167, 5,250 ... ms; the new gate
  test: 3,000, 3,084, 3,167, 3,250 ... and 8,010, 8,094, 8,177 ... ms, 36 and 36 in 3 s.
- The estimate cases passed (`WaitEstimatorTests`, 5); the rate of 0 (`LiveShowTests`): 19 bots
  marked `none` with no estimate, 6 `measured`, and the result's `noEstimate` 19.
- The seeded show (seed 81273): the visitor's place 178 (first estimate 14,750 ms, `gate_rate`),
  the skip at 4,000 ms of show time with 165 ahead, the turn at 18,733 ms, seat 58 (row C, seat
  10), `202` staged, then `201` with `chargeCount` 1, `recoveredFromTimeout` true, `settledBy`
  "retry" and `retryFoundCharge` true. The result: `sold_out`, sold 432 of 432;
  `secondTicketsRefused`, `seatLedgerMismatches`, `chargedTwice`, `chargesWithoutTicketOrRefund`,
  `ticketsWithoutOneCharge` and `outOfOrderAdmissions` 0; `durationWallMs` 33,160, `durationShowMs`
  46,046; `triedTakenSeats` 46, `races` 0, `paymentsRetried` 46; estimate errors 12 buyers (median
  15 ms, 90th percentile 16 ms) and fast-forwarded 423 (991 ms and 1,072 ms); the visitor's wait
  14,750 ms said and 15,724 ms taken; `checkComplete` true. 36,232 ms from creating the show to the
  checked result; peak heap in use 188 MiB, peak committed 212 MiB.
- The concurrency test's five seeds: captured payments equal tickets (79, 74, 85, 98 and 92), and
  every seat and money count 0. The model test: the paying run's master seed -165449125449870871
  (300 sequences, every step matched, among them 1,774 pay, 900 callback and 894 reconcile steps),
  the seat-only run's -4225062311099152990 (1,000 sequences, 30,000 steps).

### Found in M4, for later sessions

- The out-of-order check (`ARCHITECTURE.md` 6.6). The statement as designed counts buyers admitted
  after someone with a later place; a buyer passed over and never admitted has no sequence number,
  so it never counts. Mutation 1 above showed it on a whole show. The check now has two parts,
  `admittedAfterALaterPlace` and `passedOver`, summed into `outOfOrderAdmissions`; the second needs
  the number of admissions made before the bots stopped, which the show passes in. The result's
  field is unchanged.
- In development (03:23), the first full show sold one seat in 3 minutes: the bots never saw a free
  seat, because the conductor's "not yet" times were `Long.MIN_VALUE`, and `now - Long.MIN_VALUE`
  overflows to a negative number, so the snapshot was never taken. They are now a large negative
  constant (`LiveShow.NEVER`). The run was not a record.
- `BuyerRowLockTests` (M3's second review) wrote `outcome = 'waiting'`, which V6's `CHECK` refuses;
  it now writes `'stopped'`, an allowed value, and still shows the same thing.
- A third review of M3 left four untracked test classes in the working tree (written 02:30 to 02:45
  on 4 Dec): `ReviewLayerTwoRefundTests`, `ReviewReconcilerRetryTests`, `ReviewSettleLockTests` and
  `ReviewTwoKeysInsertRaceTests`. They passed in every run here and are in the counts above (6
  tests); M4 did not commit them and did not record that review. (M5's review committed them and
  recorded the review: "Third review of M3".)
  `ReviewTwoKeysInsertRaceTests` builds a `ShowSeats` through its 4-argument constructor by
  reflection; M4 kept it. M4's second review changed `ReviewLayerTwoRefundTests` in the working
  tree (still untracked): it held a second seat for a buyer who had a ticket, which the seat service
  now refuses, so it plants that hold in the seat row ("Second review of M4", item 1).
- The whole `clean verify` took 3:47 in M4's first record against M3's 2:05 (Maven's totals), and
  4:11 after the review's fixes. By the sum of Surefire's class times, 118.491 s in M3's record and
  217.910 s in M4's first: of the 99.419 s more, 85.424 s are the new show tests and the paying runs
  (`InProcessShowTests` 36.20 s, new; `SeatConcurrencyTests` 6.638 s to 29.85 s, now paying;
  `SeatModelTests` 2.070 s to 20.25 s, the paying run; `LiveShowTests` 7.832 s, new), then
  `PaymentFaultInjectionTests` (22.12 s to 29.94 s) and the third M3 review's four classes (5.107
  s). After the review's fixes the sum is 242.237 s; the review's and the fixes' tests take 25.585 s
  of it (`VisitorHoldTests` 14.29 s, the reviewer's three 10.224 s, `ShowSpeedTests` 0.823 s,
  `ShowEndReleaseTests` 0.248 s). Corrected after M4's review: this note read as if the 2 carrier
  threads slowed the fault run, which the runs do not show. On 2 carriers it took 20.39 s
  (03:46:57), 29.94 s (the first record), 20.38 s (the review's run, 04:11) and 29.61 s (after the
  fixes); on 16, M3's three runs took 29.10, 20.23 and 22.12 s. After the second review's fixes:
  4:10 in all, a sum of 241.827 s, of which the second review's new classes take 13.008 s (its two
  new `SeatServiceTests` tests are inside that class's 1.494 s), and the fault run 16.80 s.
- For M5. In-process API: `ShowService.create`, `LiveShow.view` (a `BuyerView` with what `/state`
  needs: phase, place, ahead, behind, the estimate and its basis, the first estimate, the turn, the
  hold, the payment, the queue and seat counts, `likelySoldOutBeforeYou`, `botAttemptsOnYourSeat`),
  `skip`, `extendTurn`, `hold`, `suggestedSeat`, `extendHold`, `release`, `pay`; refusals are
  `ShowActionRefused` with Section 5's codes (`not_in_queue`, `not_your_turn`, `no_extensions_left`,
  `show_ended`). Not built: away and its pause, quiet, two shows at once, one show per visitor
  (`replaced`), `leave` (`visitor_left`; the outcome `left` exists), the stream's `admitted` and
  `changes` in the state, and the 0:30 warnings (the page's). Built and to keep: the 30-minute
  ceiling (`time_cap`), the bots' stop at 3:00, and `endReason: "error"` for a failed conductor.
  The visitor's first payment in a show is staged, decided by the show (`madePayment`). Bots still
  ask the bank for `chargeCount` after each `201`.
- For M5, from M4's review. `LiveShow.view` can say `paying` with `heldUntilMs` in the past: the
  hold's time is up, but until the sweep (about a second of show time) its open payment can still
  buy the seat, so the visitor is not yet back to choosing (`ARCHITECTURE.md` 6.1, "The visitor's
  hold"); `/state` and the page should say the payment is still being settled, not that the hold ran
  out. The visitor's first hold or payment waits for their admission's write, one short statement.
  A pay from a visitor who left the queue without being admitted (done at a sell-out) is now
  refused `not_your_turn` (`show_ended` once the show ends); before, it reached the payment service
  and answered `hold_expired`.
- For M5, from M4's second review. A visitor whose payment a callback or the reconciler captured
  is shown `paying` until the conductor's next look (at most a second of show time while the hold
  has time left, every look after); a hold asked for meanwhile answers `already_holding` (the seat
  service: a buyer with a ticket holds no seat), so `/state`, not the hold's answer, tells the page
  about the ticket. A request of the visitor's that is running when the bots stop is passed over,
  and the stop applies when it ends (`LiveShow.applyStop`); M5's `away`, `quiet` and `leave` should
  end the same way. The gate counts a release that is running as a buyer choosing; `LiveShow.view`,
  and so M5's `/state`, reports `queue.choosing` from the buyers choosing alone.
- For M5, from M4's review: `leave` and the out-of-order check. `ShowCheck.PASSED_OVER` assumes that
  a buyer leaves the queue without an admission only when the bots stop or the show ends, which is
  true in M4 (only `stopBots` takes buyers out of the queue; a bot leaves only after its admission).
  A visitor who leaves the queue while the gate goes on admitting later places would count as passed
  over, and the page would say the queue was out of order. Section 5 says `leave` ends the show:
  stop the bots at the leave, as at a sell-out, so `admittedBeforeStop` is the count when the
  visitor left; or, if the gate goes on, write each buyer's own count of the admissions made before
  they left (a new column) and compare against it (`ARCHITECTURE.md` 6.6).
- For M8b: the in-process show's numbers above are the JVM's on 16 processors with 2 carriers and a
  7.9 GiB heap; the container's are to be measured. At 8 times the speed the conductor's database
  work is the bottleneck in show time (the fast-forwarded estimates were off by 833 to 1,048 ms at
  the median in the four runs of "Verified in M4", the others by 13 to 25 ms).
- For M10 and M11: `shared/show-settings.json` is read strictly, so the page cannot add fields the
  engine does not read (the file has no comments; JSON has none). The bots' arrivals are spread
  evenly over 60 s, a feel number. In the seeded show 424 of 436 admitted buyers (the first
  record; 423 of 435 after each review's fixes) waited through the visitor's fast-forward, so the
  result's main estimate figures came from 12 buyers; and the bots met no race (`races` 0) and few
  taken seats (52, 51, 45 and 47 in the four runs), so the engineer view's "at least {37} times two
  went for the same seat" will often read 0.
- The show tests' context (`@ShowTest`) runs Pretend Bank's sender, which sends every due event in
  the one test database, other contexts' leftovers included; the show's engine answers those `404`,
  and the bank counts them as sent. No test depends on another's leftover events.

### Verified in M3

All from runs on 2026-12-03 and 2026-12-04 (times in +08:00) on this Windows 11 machine, from
Windows PowerShell 5.1 after `. .\scripts\env.ps1`. They describe this machine, not production. The
payment tests run with the shipped timings: the bank client connects within 1 s and reads within 4
s, and Pretend Bank's staged answer comes after 6 s, on real sockets. Their wall clock for
`next_check_at`, claims on keys and the bank's callback times is one moved by hand (`MutableClock`);
each show's clock is moved by hand as in M2. The checks were run first on the code of a16f5c4
(23:58 on 3 Dec to 00:02 on 4 Dec), then on the code as fixed after M3's review (10ee7f1; 00:55 to
01:00 on 4 Dec), then on the code as fixed after its second review (02:00 to 02:07 on 4 Dec). The
results below are the third run's, from its `clean verify` unless said otherwise; where a result
changed, the earlier runs' are given too.

- `.\mvnw.cmd -B clean verify`, started 02:00:58 on 4 Dec: BUILD SUCCESS, 167 tests, 0 failures:
  M2's 100 (the seat tests now sell through stand-in payment rows, since V3 gives tickets a foreign
  key to their payment), 5 more in `ManagementPortTests` and `ShippedSettingsTests`, 50 new in M3,
  4 from M3's review (the reviewer's `ReviewStagedFlagTests`, and one more each in
  `ReleaseWhilePayingTests`, `IdempotencyTests` and `BackgroundLoopTests`), and 8 from its second
  review (the reviewer's `ReviewSecondKeyRaceTests`, 2 more in `MoneyCheckTests`, 1 in
  `PaymentOrderTests`, 2 in `VoidRaceTests`, and the 2 of `BuyerRowLockTests`). Maven's "Total
  time: 02:05 min", 127.22 s wall clock (`Measure-Command`), finished 02:03:05; inside it, zonky's
  initdb took 3.868 s and the server start 0.458 s. No "terminating connection" line, and no
  `postgres` process left. Surefire's times for the slow classes: `PaymentOrderTests` 24.21 s (8
  tests), `PaymentFaultInjectionTests` 22.12 s, `CallbackTests` 20.23 s, `IdempotencyTests` 12.15 s
  (8 tests), `BackgroundJobsTests` 6.590 s, `PortTests` 6.063 s, `ReleaseWhilePayingTests` 4.091 s
  (3 tests); each other class of M3 under 0.6 s. The second run, started 00:55:30: 159 tests,
  "Total time: 02:03 min", 124.70 s, initdb 3.803 s, server start 0.483 s; `PaymentOrderTests`
  24.20 s (7 tests), `PaymentFaultInjectionTests` 20.23 s, `CallbackTests` 20.22 s,
  `IdempotencyTests` 12.16 s, `BackgroundJobsTests` 6.631 s, `PortTests` 6.071 s,
  `ReleaseWhilePayingTests` 4.065 s. The first run, started 23:58:42 on 3 Dec: 155 tests, "Total
  time: 02:08 min", 129.77 s, initdb 3.816 s, server start 0.551 s; `PaymentFaultInjectionTests`
  29.10 s, `IdempotencyTests` 8.129 s (7 tests), `ReleaseWhilePayingTests` 4.039 s (2 tests).
- A late bank answer, then a retry with the same key (`PaymentOrderTests`): the first request
  answered after 4003 ms (second run: 4002 ms; first run: 4003 ms) with `202
  {"status":"unknown","reason":"bank_timeout","staged":true,"heldUntilMs":120000}`; the retry, sent
  at once, answered 5 ms later with `201`, `chargeCount: 1`, `recoveredFromTimeout: true`,
  `settledBy: "retry"` and (since the second review) `retryFoundCharge: true`, not `409
  request_in_progress`. One charge at the bank for the key, one ticket, and the money check
  `charges=1 tickets=1 refunds=0` with the three counts 0; a third request with the key replayed
  the stored `201`.
- Each order of 6.4 (`PaymentOrderTests`), each ending with one charge at the bank, one ticket and
  clean money and seat checks, the slower path naming the same ticket. The callback before the
  timeout: delivered while the request still waited for the bank; the request then answered `201`
  with `settledBy: "callback"`, `recoveredFromTimeout: false` and the callback's ticket (first run:
  `true`; changed after the review, "Review of M3", item 4). Between the timeout and the retry: the
  retry answered with the callback's ticket, `recoveredFromTimeout: true`. After the retry: the
  first copy answered `recorded: true` with the retry's ticket, the second `recorded: false`, and
  `payment_events` holds one row. The reconciler before the retry: not leased 19 s after the
  timeout, settled at 20 s (`settledBy: "reconciler"`), and the retry answered with its ticket. The
  retry and the reconciler at the same moment, three payments in one reconciler run (the reconciler
  holding the charge it found while the retry runs; the retry's charge held on its way while the
  reconciler runs; both let go at one barrier): `settled by [retry, reconciler, reconciler]`, the
  reconciler's ticket equal to the retry's each time. An answer in time: `201`, `settledBy:
  "answer"`, `recoveredFromTimeout: false`, `chargeCount: 1`, row A seat 2, block "Front centre".
  Since the second review: `retryFoundCharge` is `null` in the answers settled by the answer, a
  callback and the reconciler; and a retry after a first call that never reached the bank (`202
  bank_error`) answered `201` with `settledBy: "retry"`, `recoveredFromTimeout: true`,
  `retryFoundCharge: false` and `chargeCount: 1`, one charge in all, made by the retry's call, and
  a second key for the hold then got the same answer, byte for byte.
- A void racing a late charge (`VoidRaceTests`), the charge held on its way to the bank. The void
  first: 31 s on, the reconciler found no charge, voided the key and cancelled the payment; the held
  charge then got `voided`, and the same request made a new payment for the hold and answered `201`
  with it; the first key stayed `VOIDED`, a tombstone that moved no money; money check 1 charge, 1
  ticket, 0 refunds, the three counts 0. The charge first: it reached the bank just before the
  reconciler's void, which answered with that charge; the reconciler's step was `settled`, not
  `cancelled`, and the request named the same ticket (here the request's own answer locked the
  payment first: `settledBy: "answer"`). A payment the bank never saw (the connection dropped before
  it): `202` with `reason: "bank_error"`, `staged: false`, and no bank row; 20 s on the reconciler
  left it (`waiting`), 50 s on it voided the key and cancelled it; the retry with the same key made
  a new payment and answered `201`, one charge in all, for the new key. Since the second review, a
  payment the bank never saw whose hold was then lost: a retry after the hold was swept, and a
  second key after another buyer took the seat, each answered `409 hold_expired` with the payment's
  id and no `refund`; the key `VOIDED` at the bank, the payment `CANCELLED`, no charge or refund
  anywhere, money check 0 for every count; the retry's answer was replayed.
- Callbacks (`CallbackTests`). Both copies of a charge's event, the only news of the charge: one
  capture by `callback`, one `payment_events` row. Two copies at the same moment (two threads, one
  barrier): one `recorded: true`, one `recorded: false`, one capture. A refund's event before its
  charge's: the hold ran out and was swept, the retry's refund reached the bank but its answer was
  lost (`409 hold_expired`, `refund.status: "will_refund"`, the payment `REFUND_DUE`); the copies
  then came in the order `charge.refunded#1, charge.refunded#2, charge.succeeded#1,
  charge.succeeded#2`; the first finished the refund (`REFUNDED`), the rest changed nothing; one
  `refunds` row, naming the bank's refund; no ticket; money check `charges=1 tickets=0 refunds=1`,
  the three counts 0. A capture after the hold was lost, swept or taken by another buyer once it ran
  out: `409 hold_expired` with `refund.status: "refunded"`, the payment `REFUNDED` (reason
  `hold_lost`, settled by `retry`), exactly one refund at the bank and one here, no ticket. (Since
  the second review these retries find the staged first call's charge with a `GET` instead of
  posting it again; the results are the same.)
- Idempotency (`IdempotencyTests`). The same key while the first request waited for the staged
  answer: `409 request_in_progress`; the first then answered `202`, one payment for the hold, and
  its retry captured it: one charge. The same key with another amount or another hold: `422
  idempotency_key_reused`, and the key still replays its own `201`. An amount that is not 48: `422
  amount_mismatch`, stored and replayed, no payment. A second key for a hold whose payment is live
  found that payment (one payment, one charge). A second key sent while the first key's staged call
  still waited for the bank (from M3's review): it captured the payment (`settledBy: "retry"`,
  `recoveredFromTimeout: false`, since the second review `retryFoundCharge: true`), the first key
  then answered the same `201`, byte for byte, and each key replayed it; one payment, money check 1
  charge, 1 ticket, 0 refunds. A second key paused between its look for the hold's payment and its
  lock while the first key bought the hold (the second review's `ReviewSecondKeyRaceTests`):
  `201` for the first key's payment and ticket (seat A2), replayed as such; one payment, one charge,
  one ticket. Paying after the hold ran out: `409 hold_expired` with no `refund`, no payment, no
  charge. The store: a claim that ran out (15 s) is taken over, and its first holder can no longer
  store an answer or free the key.
- The assertion (`BankCallsOutsideTransactionsTests`): 8 bank calls inside a transaction (the
  client's 5 and the reconciler's 3 retrying ones) each failed with `IllegalStateException` ("A call
  to Pretend Bank inside a database transaction..."); nothing reached the bank; the same call
  outside a transaction worked. `pay`, `settle` and `cancel` refuse to run inside one too.
- Ports (`PortTests`: random ports, the shipped connector and filter). On the API port, 9 bank and
  callback routes answered the filter's `404` (`/bank/charges/{key}` and the charge, void, refund
  and payer routes, the callback route, `/error`, `/api/v1/../../bank/charges/{key}`, `/`), and the
  charge and void sent there never reached the bank. On the bank's port: `/api/v1/*`, `/error`,
  `/actuator/health`, `/` and two non-canonical paths got the filter's `404`; the bank's route
  answered `{"error":"no_such_charge"}` for an unknown key, and the callback route its own `400` for
  `{}`. The bank's connector binds `127.0.0.1`: 127.0.0.1 connected, `[::1]` was refused, and so was
  each of this machine's 3 other addresses (2 IPv6, 1 IPv4), on each of which the API port
  connected. (The test prints only the kinds of address. Since the second review it first asserts
  that `[::1]` reaches the API port, as it did here, so the refusal counts.) `ShippedSettingsTests`:
  port 8090, address `127.0.0.1`, pool 3, connect 1 s, read 4 s, the late answer 6 s, callbacks 2 s
  and 10 s, price 48, the two migration locations, and the jobs on as shipped (`true` in
  `application.properties`, `false` in test contexts).
- Live, the dev engine on the shipped bank port, 02:06:30 to 02:06:42 on 4 Dec (second run
  00:59:25 to 01:00:07; first run 00:02:19 to 00:02:36): `.\mvnw.cmd -B -o spring-boot:test-run
  "-Dspring-boot.run.arguments=--server.port=18080"` (another program still holds
  `127.0.0.1:8080`: `netstat -ano` at 00:46, 01:35 and 02:06 on 4 Dec), then a Node script with
  `fetch` and sockets. Port 8080 itself was therefore not checked; the filter treats every port but
  the bank's as the API port, and `ShippedSettingsTests` checks that 8080 is the shipped API port.
  Spring logged "Tomcat started on ports 18080 (http), 8090 (http)", then 8081, and "Started
  EngineApplication in 2.138 seconds (process running for 6.81)" (second run: 2.23 and 6.761; first
  run: 2.107 and 6.683; this Windows machine, JVM). `netstat -ano`: 8090 listening on `127.0.0.1`
  only; 8081 and 18080 on `0.0.0.0` and `[::]`. The management port's health answered `UP`. On
  18080: the bank's `GET /bank/charges/{key}`, its void `POST`, the callback `POST` and `/error` got
  the filter's `404`; `/api/v1/status` passed the filter (Spring's `404`: no route yet). On 8090:
  the bank's `no_such_charge`; `/api/v1/status` and `/error` the filter's `404`. 127.0.0.1:8090
  accepted a connection and `[::1]:8090` refused it, while `[::1]:18080` accepted; the machine's 4
  other addresses (two IPv6, one link-local IPv6 and one IPv4; the first run's script reported 3,
  and `PortTests` leaves link-local addresses out) each refused 8090 and accepted 18080; after the
  void sent to 18080 the key was still unknown to the bank. Stopped with `taskkill /T /F`
  (02:06:56), which left 9 `postgres` (as M1 found); `pg_ctl -m fast stop` on its data folder
  stopped them: none left (02:07:04).
- The fault-injection run (`PaymentFaultInjectionTests`): master seed `-2986885497626078914`
  (random). 1,000 holds paid for, 100 at a time: 92 first calls answered late (staged), 26 dropped
  before the bank, 248 with the bank's callbacks 2 minutes behind. First answers: 882 `201`, 118
  `202` (92 `bank_timeout`, staged; 26 `bank_error`, not staged). At the end: 1,000 payment rows,
  969 `CAPTURED`, 22 `REFUNDED`, 9 `CANCELLED`, none open; settled by the answer 882, the retry 75,
  a callback 29, the reconciler 5; 118 timed out; 9 voids; 2,075 callback copies taken, 1,062 of
  them duplicates dropped, and for 13 charges the refund's event came before the charge's; 519
  reconciler runs, stopped mid-step 9 times and rerun. The money check over the 1,000 shows, with
  the second review's definitions: `charges=991 tickets=969 refunds=22 chargedTwice=0
  chargesWithoutTicketOrRefund=0 ticketsWithoutOneCharge=0`; the seat checks
  `secondTicketsRefused=0 seatLedgerMismatches=0`. Every `201` named the ticket in the database.
  Set-up 1,024 ms; every request answered by 16,857 ms; all settled after 21 drain rounds, at
  19,155 ms. Rerun alone, 02:05:00 to 02:05:35, with that seed: the same plan and end (969, 22, 9;
  charges 991, tickets 969, refunds 22; the three counts 0; 118 timed out; 9 voids); settled by the
  answer 882, the retry 75, a callback 28, the reconciler 6; 14 refund events first; 505 reconciler
  runs, stopped 10 times; every request answered by 17,606 ms.

  Rerun at 02:03:50 to 02:04:28 with the second run's seed (`-Dseatrush.seed=-4143159563245099507`):
  that run's plan (97 late, 30 dropped, 249 behind), and an end that differs as the second review's
  change to retries after a lost hold predicts: 963 `CAPTURED`, 24 `REFUNDED`, 13 `CANCELLED`
  (second run: 963, 27, 10); charges 987, tickets 963, refunds 24 (second run: 990, 963, 27); 13
  voids (10); settled by the answer 873, the retry 75 (78), a callback 32 and the reconciler 7; 127
  timed out, as before; the three counts 0. Replaying that seed's plans outside the test (the
  logic of `Plan.of`, in a scratch Java file; for each of the three seeds recorded here it gave the
  test's own late and dropped counts) found exactly 3 payments whose first call is dropped before
  the bank, whose hold is then lost, and which then retry: on the second run's code each retry
  charged and refunded, now each voids its key. The second run (on 10ee7f1), that seed: first
  answers 873 `201`, 127 `202` (97 `bank_timeout`, staged; 30 `bank_error`, not staged); 2,089
  callback copies taken, 1,072 duplicates dropped, refund events first 15; 505 reconciler runs,
  stopped 5 times; `charges=990 tickets=963 refunds=27`, the three counts 0; set-up 1,011 ms; every
  request answered by 16,457 ms; all settled after 20 drain rounds, at 17,273 ms. Rerun on 10ee7f1,
  00:58:36 to 00:59:13, with the first run's seed (`-Dseatrush.seed=-5818817476572737829`): the
  first run's plan (91 late, 26 dropped, 235 behind) and its end (973 `CAPTURED`, 20 `REFUNDED`, 7
  `CANCELLED`; charges 993, tickets 973, refunds 20; the three counts 0; 117 timed out, as in the
  first run).
  The first run, that seed: settled by the answer 883, the retry 77, a callback 29, the reconciler
  4; 2,074 copies taken, 1,061 duplicates dropped, refund events first 14; 653 reconciler runs,
  stopped 7 times; set-up 1,114 ms, every request answered by 20,930 ms, all settled after 17
  drain rounds, at 26,159 ms. The counts that depend on thread timing differ from run to run: the
  rerun on 10ee7f1 had the same settled-by counts (883, 77, 29, 4), 13 refund events first,
  667 reconciler runs and 7 stops; a rerun of the first run's code at 00:01:15 had the reconciler
  5, the retry 76, refund events first 12, stops 6.
- Money check must fail (`MoneyCheckTests`, ledger rows planted past the payment code), with the
  second review's definitions: a second charge for a buyer with one ticket: `chargedTwice=1
  chargesWithoutTicketOrRefund=1`; a charge for a buyer without a ticket:
  `chargesWithoutTicketOrRefund=1` and `chargedTwice=0` (earlier runs: both 1, under the old
  `chargedTwice`); two charges for a buyer without a ticket: `chargedTwice=1
  chargesWithoutTicketOrRefund=2`; the ticket's charge held against another payer:
  `ticketsWithoutOneCharge=1` and the other two 0 (the old check counted only `chargedTwice=1`); the
  ticket's charge refunded at the bank: `ticketsWithoutOneCharge=1`; the charge's amount set to 47:
  `ticketsWithoutOneCharge=1`.
- Pretend Bank (`PretendBankTests`): a key charged twice is one charge (the second `replayed`); the
  same key with another amount gets `422`; a void first refuses a later charge (`voided: true`, no
  amount); a void after a charge answers with the charge and changes nothing; a refund twice is one
  refund; no charge or a void cannot be refunded (`404`, `409`); the payer query lists one show's
  charges. An event's first copy fell due 2 s after the charge (not at 1,999 ms), the second 2,528
  ms later (second run: 1,513 ms; first run: 2,440 ms; the gap is 1 to 3 s, fixed by the event's
  id), then nothing more; a late charge's event fell due 16 s after the charge; the refund-first
  rule chose 196 of 400 random keys (second run: 209; first run: 177).
- The release (`ReleaseWhilePayingTests`): refused with `PaymentInProgress` while the payment was
  `UNKNOWN`, the seat still held; after the capture, `HoldExpired`. A release that waited for the
  seat's lock while a payment was being recorded (another transaction held the lock and had inserted
  the payment; the test waited until `pg_stat_activity` showed the release waiting on a lock)
  answered `PaymentInProgress[]`. A release during the real pay request (from M3's review: another
  transaction kept the buyer's row locked, so the pay request, having locked the seat, waited in
  its payment's foreign-key check; the test waited until `pg_blocking_pids` showed the release
  waiting for the pay request) answered `PaymentInProgress[]`, and the pay request then answered
  `201` (`settledBy: "answer"`), the seat `SOLD`, money check 1 charge, 1 ticket, 0 refunds.
- The jobs on their own (`BackgroundJobsTests`): started by hand, the sender delivered a staged
  payment's callback once the clock reached it (settled by `callback`), and the reconciler voided
  and cancelled a payment the bank never saw, 51 s on; both stopped (`copies sent 2, reconciler runs
  3`). The loop under them (`BackgroundLoopTests`, from M3's review): a start while a stop still
  waited for a run in progress left only the new thread running; the old one ended with its run.
- M2's tests on the new schema, in that run: the concurrency test's seeds 1 to 5 printed races 4660,
  4672, 4917, 4635 and 4801, triedTakenSeats 5060, 4981, 4763, 4951 and 4901, sold 97, 99, 96, 99
  and 98, and 0 for the three counts (second run: races 4756, 5042, 4611, 4512 and 4904,
  triedTakenSeats 4943, 4633, 5108, 5076 and 4803, sold 98, 98, 97, 98 and 98; first run: races
  4893, 4881, 4696, 4742 and 4759, triedTakenSeats 4740, 4741, 5013, 4843 and 4959, sold 98, 97,
  97, 97 and 98); the model's master seed was `4990940844211649391` (second run:
  `7245991768781401494`; first run: `5555052875928518928`), and all 1,000 sequences matched;
  checker-must-fail, the crowd of seed 1 on the broken path: `sold=4161 seatLedgerMismatches=4064
  seatsWithTwoTickets=100` (first run: 4062 mismatches). The statement check found 7 statements
  that use `:now` (M2's 6 and the pay request's lock of its hold) and no violation. PostgreSQL
  logged 2,573 `ERROR:` lines (second run: 2,612; first run: 2,633), none from a payment path: the
  kinds M2's seat tests cause (2,216 `seats_one_hold_per_buyer`, 295 `tickets_one_per_buyer`, 59
  `tickets_one_per_payment`, 1 `tickets_one_per_seat` and the planted deadlock) and, new, the one
  `BuyerRowLockTests` plants ("could not obtain lock on row in relation "seats"", its `NOWAIT`).
- Mutation runs, 23:48 to 23:51 on 3 Dec: copies of `engine/` in the scratchpad, each with one
  change, run with `-o -f <copy>\engine\pom.xml` from the repository root and the repository's
  embedded PostgreSQL folder (`-Dseatrush.test.pg.dir`), on the code as it was at 23:48 (its main
  code differs from the committed code only by one comment's place; the tests changed later as
  "Found in M3" says).
  1. The timeout path without `idempotency.retryable(claim)`: `aLateAnswerThenARetry...` and the
     same-key test in `IdempotencyTests` failed: the retry got `409 request_in_progress`.
  2. `settle()` without its "already settled" check: 3 tests failed (the callback after the retry
     and the same-moment test got `500`s; the refund-event-first test's order); the log had 26 "did
     not move as its lock promised": the conditional state moves refused to turn a captured payment
     into a refund, so the failure was loud, not a wrong refund.
  3. A void that overwrites a charge (`ON CONFLICT (key) DO UPDATE ... 'VOIDED'`): the charge-first
     race failed (the reconciler `cancelled` a charged payment). The fault-injection run, run on
     this copy too, passed: its interleavings never met that window (a status query that finds
     nothing, then the charge, then the void), so only the dedicated test covers it.
  4. The release looking for a payment inside its own update (`... AND NOT EXISTS (SELECT ...
     payments ...)`): the race test's release answered `Released[seatId=2]` though a payment had
     been recorded while it waited; the other release test passed.

  A fifth, from M3's review, the same way: the pay request reading its hold without `FOR NO KEY
  UPDATE` failed the new release test, on the code of a16f5c4 with the review's new tests (00:52:00
  to 00:52:21 on 4 Dec) and, whole suite, on the fixed code, where it was the only failure of 159
  (01:04:50 to 01:07:09; "Review of M3", item 2).

  The second review's fixes were checked the other way round: each fix's tests, run on the code of
  10ee7f1, failed as expected (01:56:10 to 01:57:08 on 4 Dec: 34 tests, 12 failures, all of them
  the new or changed assertions; "Second review of M3").

### Review of M3 (2026-12-04): each problem reproduced, then fixed or recorded

The review re-ran every check from 00:11 to 00:40 on 4 Dec on a16f5c4 (all matched; it found no
false number here) and passed M3, with two should-fix problems and five minor ones. Its test,
`ReviewStagedFlagTests`, is valid and kept as written. Every "before" below was run on the code of
a16f5c4 with the new tests added (00:47 to 00:52), every "after" on the fixed code (00:54 to
01:07); the copies with one change were built from the scratchpad with `-f` from the repository
root.

1. A staged first call that failed for a real reason said `staged: true` (should-fix). The `202`
   set `staged` from the header alone, so a staged call that failed without timing out (a dropped
   connection, as run here; by the code, also a connect timeout or a server error) answered
   `{reason: "bank_error", staged: true}`, against Section 5 ("A real timeout says false"), Section
   3 and Appendix A ("We caused this timeout on purpose"). Before (00:47:41 to 00:47:53):
   `ReviewStagedFlagTests` failed, the pay request answering `202
   {"reason":"bank_error","staged":true,...}` for a staged first call dropped before the bank.
   Fix: `staged` is true only if the call carried the header and its read timed out, the one way
   the late answer ends (`PaymentService.bankFailed`). After (00:54:05 to 00:55:09, and in the
   clean verify): it answers `staged: false`; the staged timeout still answers `staged: true` after
   4 s, and the payment the bank never saw `staged: false`. The column `payments.staged` still
   records only that the first call carried the header (for M5, "Found in M3").
2. Half of the release guarantee of 6.3 had no test (should-fix). `ReleaseWhilePayingTests` played
   the pay side with a transaction of its own, so nothing checked that the real pay request keeps
   the hold's seat locked while it records its payment. The code was right. The new test
   `aReleaseDuringThePayRequestWaitsForItsPaymentAndRefuses`, the review's probe as a test (another
   transaction keeps the buyer's row locked, so the pay request, having locked the seat, waits in
   its payment's foreign-key check; a release started then must wait for the pay request, then
   refuse), passed on a16f5c4 (00:50:42 to 00:51:21: `PaymentInProgress[]`, the pay request `201`)
   and failed on a copy whose pay request reads the hold without `FOR NO KEY UPDATE` (the review's
   change; 00:52:00 to 00:52:21): "The release did not wait for the pay request recording its
   payment: Released[seatId=2]", while the older race test passed on that copy. The same change
   in a copy of the fixed code, whole suite (01:04:50 to 01:07:09): 159 tests, 1 failure, this
   test, with the same message.
3. The Status overstated one check (minor). True: "`/bank/*` answers `404` on port 8080" ran on
   18080 (the dev engine) and on random API ports (`PortTests`), because another program holds
   `127.0.0.1:8080` (still at 00:46 on 4 Dec, `netstat -ano`). The Status entry, "Last updated" and
   M3's heading now say so, as M1's do; the check waits for the port.
4. Two definitions of `recoveredFromTimeout` disagreed (minor). Section 5 said a call that "timed
   out or failed before it was captured"; the code also set the flag when a call timed out after
   another path had captured the payment, so two answers for one payment could differ. Before
   (00:50:42 to 00:51:21): the new test
   `IdempotencyTests.aSecondKeyThatCapturesWhileTheFirstStillWaitsGetsTheSameAnswer` failed: the
   second key captured the payment while the first key's staged call waited and answered
   `recoveredFromTimeout: false`; the first key, after its timeout, answered `true` for the same
   payment and ticket. Picked: Section 5's definition, fixed when the payment is captured, the only
   one under which every answer about a payment agrees (an answer stored before a late timeout
   cannot change). Fix: a call that fails after another path settled the payment changes nothing
   (the statement that set the flag then is gone). After (00:54:05 to 00:55:09): the two answers
   were the same, byte for byte. One recorded result changed: the callback before the timeout now
   answers `recoveredFromTimeout: false` (it answered `true`); Section 5 and 6.4 say why.
5. Section 12 promised payments in two tests that M3 did not change (minor). True: the concurrency
   and model tests sell through stand-in payment rows, and the fault-injection run gives each
   payment a show of its own, so no test runs real payments for many buyers in one show. Section
   12 now says what is not built, and M4's section has the work and a "Done when" item ("From M3's
   review").
6. A start after a stop that gave up waiting left the old loop thread running (minor). Reproduced
   with the other case the review named, a start while a stop still waits for a run in progress
   (no 30 s wait needed). Before (00:50:42 to 00:51:21): the new test
   `BackgroundLoopTests.aStartWhileAStopWaitsForARunLeavesOnlyTheNewThreadRunning` failed: "the old
   thread ends once its run in progress ends: Expecting value to be true but was false", the old
   thread still looping 10 s after its run ended. Fix: each start has a number, and a thread loops
   only while the loop runs and the newest start is its own. After (00:54:05 to 00:55:09): passed.
   The engine stops the jobs only when it shuts down, so this could not happen there.
7. Reflection hints for the bank's HTTP payloads in a native image (minor, a note for M7). Not
   reproduced: there is no GraalVM here. What can run here was run: Spring's AOT step on a scratch
   copy of the fixed code (`.\mvnw.cmd -B -o -f <copy>\engine\pom.xml compile
   spring-boot:process-aot`, 01:00:28 to 01:00:37) wrote reflection hints for the controllers'
   declared types only (`PretendBank.ChargeRequest`, `PretendBankController.ChargeAnswer` and
   `PayerCharges`, `BankCallback`) and none for the `RestClient` payloads (`BankClient.ChargeBody`,
   which the review did not list, `BankCharge`, `BankRefund`, `BankClient.PayerCharges`,
   `PretendBankOutbox.Event`) or the `ResponseEntity<?>` bodies
   (`PretendBankController.RefundAnswer`, `BankProblem`). Whether the native image then fails is
   for M7's native job; the code is left alone. M7's list of expected native failures and Section
   14 now name these types.

### Second review of M3 (2026-12-04): reproduced, then fixed or recorded

The review re-ran every check from 01:09 to 01:34 on 4 Dec on 10ee7f1 (all matched; it found no
false number here) and passed M3, with one should-fix problem and four minor ones. Its test,
`ReviewSecondKeyRaceTests`, is valid and kept as written. Every "before" below was run on the code
of 10ee7f1 with the new tests added (01:36:05 to 01:36:17 for the reviewer's test alone; 01:56:10 to
01:57:08 for all the new and changed tests: 34 tests, 12 failures, each one expected), every "after"
on the fixed code (01:59:09 to 02:00:30: those tests and 3 more classes, 47 tests, 0 failures; then
the clean verify, "Verified in M3").

1. A second idempotency key for a hold could answer, and store, `409 hold_expired` for a hold the
   first key had just bought (should-fix). `open()` looked for the hold's live payment, read the
   show clock, then locked the seat only if it was still `HELD` with time left; a request paused
   between the look and the lock, while the other key recorded its payment, got the bank's answer
   and sold the seat, found the seat `SOLD` and answered `hold_expired` without looking again.
   Before (01:36, and again at 01:56): the first key `201` for seat A2, the second key
   `409 {"code":"hold_expired",...}` with no payment id, replayed by a third request as final;
   money one charge, one ticket. Fix (the review's suggestion): when the lock finds no seat held
   with time left, the request looks for the hold's live payment again, in a statement of its own,
   which reads the newest commits, and takes it if there is one. After (01:59 to 02:00, and the
   clean verify): the second key answered `201` for the first key's payment and ticket, and the
   replay was that `201`. `ARCHITECTURE.md` 6.4 ("As built") says so and names the one case left,
   in which each answer is true when given: a payment whose insert has not committed when the lock
   finds the hold run out, made by a request that read the show time before the hold ran out.
2. `chargedTwice` counted a buyer charged once without a ticket (minor). Reproduced (01:56):
   `MoneyCheckTests`' planted charge for a buyer with no ticket printed `chargedTwice=1
   chargesWithoutTicketOrRefund=1`, so Appendix A's "{1} buyer was charged twice" would have been
   untrue. Fix: `chargedTwice` counts buyers with two or more net charges (a buyer has at most one
   ticket), and `ticketsWithoutOneCharge` also requires the ticket's charge to come from its own
   buyer. Without that payer check, a case only the old `chargedTwice` caught would be lost: a
   ticket's charge held against another payer. With `chargesWithoutTicketOrRefund` and
   `ticketsWithoutOneCharge` at 0, each net charge is the price, from the buyer of a ticket of its
   own, so the old rule (no buyer's net charges exceed the price times their tickets) still holds.
   Before (01:56): the buyer charged once without a ticket gave `chargedTwice=1` (expected 0); the
   ticket charged to another payer gave `chargedTwice=1 ticketsWithoutOneCharge=0` (expected 0 and
   1). After (01:59 to 02:00): `charges=2 tickets=1 refunds=0 chargedTwice=0
   chargesWithoutTicketOrRefund=1 ticketsWithoutOneCharge=0`, and `charges=1 tickets=1 refunds=0
   chargedTwice=0 chargesWithoutTicketOrRefund=0 ticketsWithoutOneCharge=1`; a buyer without a
   ticket charged twice: `chargedTwice=1 chargesWithoutTicketOrRefund=2`, before and after.
   `ARCHITECTURE.md` 6.4 and 6.6 give the new definitions; Appendix A gets a line for
   `chargesWithoutTicketOrRefund`, in the result and in the engineer view, which had only the other
   two; M4's "Done when" now prints all three.
3. The `201` did not say whether a retry found an earlier try's charge or made one, and a retry
   for a payment whose hold was gone charged, then refunded (minor). Both reproduced (01:56). After
   a `202 bank_error` (the first call dropped before the bank), the retry's own call made the charge
   and answered `201` with `settledBy: "retry"` and `recoveredFromTimeout: true`, the same as a
   retry that found the staged charge, so Appendix A's line ("Your first try did reach the bank")
   would have been untrue. And after a `202 bank_error`, a retry once the hold had been swept, or a
   second key once another buyer had taken the seat, charged, found the hold gone and refunded:
   `409 hold_expired` with `refund.status: "refunded"`. Fixes: (a) `retryFoundCharge` in the `201`:
   for `settledBy: "retry"`, the bank's `replayed` for the retry's call; null for the other paths.
   It is stored with the payment (`payments.retry_found_charge`, migration V5, with a `CHECK` that
   it is set exactly when a retry captured the payment), so every answer about the payment agrees.
   (b) A bank call that is not a payment's first looks at the hold first; if the hold is gone, no
   new charge: the request asks the bank for the key, settles (and so refunds) a charge an earlier
   try made, or voids the key and cancels the payment, answering `409 hold_expired` with no refund.
   Before (01:56): 5 `PaymentOrderTests` and 2 `IdempotencyTests` failed on the missing field; the 2
   new `VoidRaceTests` failed on `refund.status: "refunded"`. After (01:59 to 02:00): the dropped
   first call's retry answered `retryFoundCharge: false`, and a second key the same body; the staged
   retry and the second keys `true`; the answer, callback and reconciler paths `null`; the two
   lost-hold cases `409 hold_expired` without a refund, the key `VOIDED`, the payment `CANCELLED`,
   money 0 for every count. The captures after a lost hold that an earlier try had charged
   (`CallbackTests`) still end `REFUNDED` once. The fault run with the second run's seed shows the
   change ("Verified in M3"): 3 payments `CANCELLED` instead of `REFUNDED`, the number of its plans
   with a dropped first call, then a lost hold, then a retry.
4. `PortTests` checked that `[::1]` cannot reach the bank's port without first checking that
   `[::1]` reaches the API port (minor). On a host without IPv6 loopback the check would pass
   without testing anything. Confirmed by reading the test; it cannot fail here, where `[::1]`
   works. Fix (the review's): the test first asserts that `[::1]` reaches the API port, which
   listens on every address, so the refusal counts; on a host without IPv6 loopback it fails and
   says why. After (01:59 to 02:00, and the clean verify): passed, printing that the API port
   accepted `[::1]` and the bank's port refused it.
5. The buyer's row, a rule for M4 (minor). 6.3's list of what a request that keeps a seat's lock
   can wait for left out the buyer's row: the foreign keys to `buyers (show_id, id)` take
   `FOR KEY SHARE` on it, and an update of `admission_seq` or `place` (columns of full unique
   constraints), which M4's admissions write, locks it `FOR UPDATE`. No failure today: no engine
   statement updates, deletes or locks a buyer's row (searched in `engine/src/main`); only tests do,
   on purpose (`ReleaseWhilePayingTests`, and the new one). Shown by a new test
   (`BuyerRowLockTests`, 01:56 and after): a hold whose buyer's `admission_seq` was being updated
   waited for that update, its seat locked (another transaction's `NOWAIT` lock on the seat failed
   with `55P03`), then got the seat; an update of `outcome` did not make the hold wait. No code
   changed. `ARCHITECTURE.md` 6.3 now lists the buyer's row, and M4's section has the rule: an
   admission transaction must not wait for a seat's lock or a payment's.

### Third review of M3 (2026-12-04): recorded and closed in M5's review

A third independent review of M3 ran early on 4 Dec, at commit `8b880b9` (the second M3 review's
fixes). It passed M3: every check it re-ran matched, and it found no false number here. It reported two
should-fix problems and four minor ones, all about tests or wording, not money, and left four test
classes untracked in the working tree (6 tests). M4 and M5 ran them in every build and counted them
(Status, "Found in M4"), but committed neither the tests nor this record; M5's review did both. Each
kept test was first shown to fail on a copy of the code with what it guards taken out (copies under
`.tools/`, one change each, 09:42 to 09:45 on 4 Dec), and to pass on the code as it is (the clean
`verify` in "Verified in M5").

1. Should-fix: no test failed if `settle()` stopped locking the payment row (D36; 6.4, step 1).
   Kept as written: `ReviewSettleLockTests` (a second settle of a payment starts while the first,
   holding the payment's lock, waits at its sale). With `settleLocked`'s `lock(paymentId)` made
   `findRequired(paymentId)` (09:42:50 to 09:43:12) it failed: expected "the first settle's lock on
   the payment", but was "the seat, past the payment: it read the payment as open while the first
   settle had it".
2. Should-fix: the refund after layer 2 refuses a ticket never ran through `PaymentService`. Kept:
   `ReviewLayerTwoRefundTests` (the answer path, and the callback path with a retry after it), as
   M4's second review changed it (it plants the second hold in the seat row, since a buyer who has a
   ticket now gets no hold). With `settle()` throwing the ticket's refusal on instead of refunding
   (09:43:12 to 09:43:35), both tests failed (`500` for the `409 payment_refunded`).
3. Minor: `ARCHITECTURE.md` Section 5's `payment_refunded` row said it should never be seen, "as
   `secondTicketsRefused` should stay 0"; a refusal for the buyer is not counted there. The row now
   says that, and that the API cannot reach that refusal since M4's second review (a buyer who has a
   ticket gets no hold, `already_holding`), the rule this review asked M4 to state.
4. Minor: no test checked that the reconciler's bank calls are retried. Kept:
   `ReviewReconcilerRetryTests`, with the bound M5 changed ("Found in M5"). Without
   `@EnableResilientMethods` (09:43:35 to 09:43:56): 1 try where 3 were expected, and the
   one-failure test threw the fault's `BankUnavailableException`.
5. Minor: no test ran two keys racing to insert a payment for one hold. Kept:
   `ReviewTwoKeysInsertRaceTests`. With `open()` throwing the duplicate key on instead of taking the
   other key's payment (09:43:56 to 09:44:15): `500` where `201` was expected, PostgreSQL logging the
   `payments_one_live_per_hold` violation.
6. Minor, recorded for M11 and not changed: two pay answers do not let the page say what happened.
   A same-key retry that finds its payment voided by the reconciler makes a new payment and answers
   `201` with another `paymentId` and `settledBy: "answer"`, like a plain first answer; and when two
   keys race for one hold, the first key's own answer says `settledBy: "retry"`,
   `retryFoundCharge: false`. M11, which writes the page's words for each answer, decides how the
   page tells these apart.

### Found in M3, for later sessions

- A first recorded run (23:52:13 to 23:54:20 on 3 Dec, 155 tests green, 126.90 s) was set aside as
  evidence. In it the "same moment" test's reconciler leased none of its 4 payments (`settled by
  {retry=4}`): with the fault run's 1,000 shows in the context, its lease ran after the retries had
  settled them. And the fault run had no staged `202`: callbacks settled all 116 late answers before
  the 4 s timeout, because its clock moved a fixed step per loop, so its speed against real time
  followed the machine's load. Earlier runs drifted the same way: the same-moment test's reconciler
  leased 4 of 4 when the class ran alone (23:3x), 0 at 23:41 and 1 at 23:47, after the fault run;
  the fault run's staged `202`s were 90 of 116 late first calls at 23:41 (when its reconciler
  settled nothing: follow-ups came only after every first answer, so callbacks, due 16 s after a
  late charge, always beat the reconciler's look at 20 s) and 49 of 95 at 23:47. Now the same-moment
  test makes both paths meet (three payments, three orders), each payment's follow-up comes right
  after its own first answer, a quarter of the payments have their callbacks 2 minutes behind, and
  the fault run's clock runs at three times real time. The port test also printed this machine's
  addresses; it now prints only their kinds.
- In a Java text block, the incidental indentation is removed from every line: `"SELECT " + COLUMNS
  + """` followed by an indented ` FROM ...` lost its leading space (`settled_at_wall_msFROM`, found
  at 23:30). Join such pieces with ordinary strings.
- The bank's late answer is a real `Thread.sleep` of 6 s on a Tomcat thread of the bank's connector,
  after the commit and outside the bank's pool. Under load (8 in 100 bot payments are staged, M4),
  each holds one of that connector's threads for 6 s. The second connector gets Tomcat's own
  defaults (200 threads), not Boot's `server.tomcat.*` settings, and Boot's virtual-thread executor,
  if turned on, applies to the main connector only: M5 or M8b should set them for it.
- Each `201` asks the bank for `chargeCount` (one more call); M4 may skip it for bots, which do not
  read their answer.
- PostgreSQL logs nothing for M3's paths in a green run; its `ERROR:` lines are still M2's seat
  tests at work (2,633 in the first recorded run, 2,612 in the run after the review, 2,573 after
  the second: `seats_one_hold_per_buyer`, the three ticket constraints, and the planted deadlock),
  plus, since the second review, `BuyerRowLockTests`' planted `NOWAIT` refusal.
- For M4: the pay request takes `staged` from its caller (the visitor's first payment in a show, 8
  in 100 bot payments). `PaymentSettings.STANDARD` (price 48, the timeouts, the reconciler's
  intervals) and `PretendBankSettings.STANDARD` move into `shared/show-settings.json`.
  `paymentsRetried` is not counted yet. A show may leave `OpenShows` only once its payments are
  settled: the reconciler serves only the shows there. The end-of-show check is `SeatCheck` plus
  `MoneyCheck`, after waiting up to 30 s for the reconciler. Releasing a show's open holds at its
  end meets `PaymentInProgress` for holds whose payment is open: leave those to the payment.
- For M5: `PaymentAnswer` carries the status and body as the API sends them
  (`application/problem+json` for errors; `Idempotency-Replayed: true` on a replay). The request
  hash covers the method, the path and the request's fields as sorted JSON, not the raw body; M5
  decides whether to hash the raw bytes. Codes from M3: `hold_expired`, `payment_refunded` (new),
  `request_in_progress`, `idempotency_key_reused`, `amount_mismatch`, `internal_error` (with
  `errorId`); the `202`'s `reason` is `bank_timeout` or `bank_error`. `GET /payments/{id}` can use
  `PaymentService.find` and `outcome`. From M3's review: `you.payment.staged` in `/state` must say
  what the `202` said (true only for a staged call whose read timed out), so it cannot be read from
  `payments.staged` alone, which records only that the first call carried the header; and
  `recoveredFromTimeout` read from `payments.timed_out` agrees with every stored answer, since the
  flag no longer changes once the payment is captured.
- For M11: a `202` with `reason: "bank_error"` (the bank could not be reached, or answered with a
  server error) needs words of its own. Appendix A's line for `staged: false` says "the server was
  slow", which is the unstaged timeout's case, and since M3's review a staged call that failed this
  way says `staged: false` too.
- From M3's second review, for M4: admissions write `admission_seq` (and maybe `place`), columns of
  full unique constraints, so each such update locks the buyer's row `FOR UPDATE` until it
  commits, and a hold, pay request or sale of that buyer waits for it while keeping its seat's lock
  (`ARCHITECTURE.md` 6.3, `BuyerRowLockTests`). An admission transaction must not wait for a seat's
  lock or a payment's. And `chargedTwice` now counts buyers with two or more net charges: a show's
  `result` needs `chargesWithoutTicketOrRefund` too, as Section 5 already lists.
- From M3's second review, for M5: `you.payment` in `/state` carries `retryFoundCharge` (Section 5),
  read from `payments.retry_found_charge`, so the page's words for a retry survive a reload.
- From M3's second review, for M11: Appendix A's line for `settledBy: "retry"` ("Your first try did
  reach the bank...") is for `retryFoundCharge: true`; `false` has its own line, and so does a
  non-zero `chargesWithoutTicketOrRefund`, in the result and in the engineer view.
- PowerShell: `Select-Object -First N` on Maven's own output still stops Maven early (M1); this
  session wrote Maven's output to a file and searched the file.

### Verified in M2

All from runs on 2026-12-03 (times in +08:00) on this Windows 11 machine, from Windows PowerShell
5.1 after `. .\scripts\env.ps1`. They describe this machine, not production. The checks were run
first on the code of 04320c2 (21:00 to 21:10), then on the code as fixed after the review (22:05 to
22:15). The results below are the second run's, on the code as committed (the runs from 22:05 to
22:10, the mutation copies among them, had three lines of `SeatModelTests` wrapped differently,
nothing else); where a result changed, the first run's is given too.

- `.\mvnw.cmd -B clean verify`, started 22:14:00: BUILD SUCCESS, 100 tests, 0 failures (M1's 23,
  with the Flyway test now expecting V1 and V2; M2's 68; the review's 3 `Review*` tests; 6 written
  for its fixes). Maven's "Total time: 31.756 s", 33.24 s wall clock (`Measure-Command`), finished
  22:14:34; inside it, zonky's initdb took 4.138 s and the server start 0.469 s. No "terminating
  connection" line, and no `postgres` process left. (On 04320c2, 21:09:08: 91 tests, "Total time:
  31.879 s", 33.35 s wall clock, initdb 4.199 s, server start 0.469 s. A run at 21:00:11, before
  the last changes listed under "Found in M2", had 90 tests and "Total time: 31.691 s". After the
  review, the runs at 21:55:19, with the sweep's subquery still written `IN (...)` ("Review of
  M2", item 1), and at 22:06:32 also passed 100 tests, "Total time" 32.611 s and 32.303 s.)
- Concurrency (`SeatConcurrencyTests`, in that run; 5,000 buyers on virtual threads, 100 seats,
  holds of 200 ms of show time on the system clock, the sweeper every 50 ms). Each seed printed:

  | Seed | races | triedTakenSeats | secondTicketsRefused | seatLedgerMismatches | seatsWithTwoTickets | sold | holds | sales finding the hold gone | sales after the hold's end | seats freed by sweeps (sweeps) | wall ms |
  |---|---|---|---|---|---|---|---|---|---|---|---|
  | 1 | 4848 | 4857 | 0 | 0 | 0 | 98 | 269 | 104 | 101 | 8 (17) | 1726 |
  | 2 | 4676 | 5039 | 0 | 0 | 0 | 99 | 276 | 96 | 94 | 18 (13) | 1331 |
  | 3 | 4297 | 5407 | 0 | 0 | 0 | 99 | 258 | 94 | 89 | 5 (14) | 1439 |
  | 4 | 4933 | 4698 | 0 | 0 | 0 | 100 | 227 | 78 | 75 | 1 (16) | 1409 |
  | 5 | 4957 | 4778 | 0 | 0 | 0 | 100 | 282 | 105 | 109 | 21 (22) | 1610 |

  For each seed the test also checked: every sale the engine reported is a ticket and there is no
  other; no buyer has two tickets; replaying the show's stream gives every seat's final state; no
  sweep failed. On 04320c2 (21:09:08) the five seeds printed races 4941, 5156, 4939, 4839 and
  4593, triedTakenSeats 4728, 4540, 4803, 4762 and 5137, sold 99, 100, 98, 100 and 100, and 0 for
  each of the three checks. The seed fixes the buyers' plans, not which thread wins, so these
  counts change from run to run. While the crowd was being designed (20:55), a version that spread
  the buyers' arrivals over a second counted 18 to 224 races a seed (and 0 to 3 seats freed by
  sweeps); the final one lets everyone loose at once and has buyers pause before trying again.
- Two shows (`TwoShowsTests`, in that run): one show at normal speed and one fast-forwarded 8
  times, on one clock moved by hand, both holding seats 1 and 2. After 20 s of wall time (20 s and
  160 s of show time), the fast show's sweeper had freed its two holds and its stream had the two
  frees; the normal show's seats were still held and its stream had none. After 100 s more, the
  normal show's sweeper freed its own two (at 120 s of its time) into its own stream only. The sweep
  statement without its show filter, run once in a transaction rolled back, would have freed the
  normal show's 2 holds, so the setup would catch it.
- Statement check (`ShowFilterCheckTests`, in that run): it found 6 statements that use `:now` in
  `engine/src/main` (all in `SeatService`: freeing the buyer's own expired hold, the hold, the
  next-best fallback, the best free seat, the extension, the sweep, now with its `SKIP LOCKED`
  subquery) and no violation. A planted Java file whose sweep lacks the filter failed it at
  `Planted.java:5`; the other planted cases (a subquery without its filter, the filter on another
  parameter or outside the `WHERE`, literals joined by `+`, `:now` inside comments or quotes, an
  `INSERT` using `:now`, a `.sql` file, and since the review the branches of `UNION`, `INTERSECT`
  and `EXCEPT` and statements after a `;`) gave the expected results.
- Checker must fail (`CheckerMustFailTests`, in that run): two buyers holding and paying for one
  seat on the broken path: `sold=2 secondTicketsRefused=0 seatLedgerMismatches=1
  seatsWithTwoTickets=1`. The concurrency test's crowd of seed 1 on the broken path: `sold=4161`
  (for 100 seats), `seatLedgerMismatches=4064`, `seatsWithTwoTickets=100`, as on 04320c2 (the
  review's run had 4062 mismatches: that count depends on thread scheduling, `sold` on the seed).
  The same two-buyer steps on the engine's path: one ticket, a clean check. The schema copy lacks
  `tickets_one_per_seat` and `seats_fields_match_status` and nothing else (a test compares it with
  `public`).
- Model (`SeatModelTests`, in that run): master seed `-3359016194140798865`, 1,000 sequences of 30
  steps, 30,000 steps, every one matching the model. One sequence rerun, 22:14:57: `.\mvnw.cmd -B
  -o -pl engine test "-Dtest=SeatModelTests#randomSequencesOfSeatStepsMatchTheModel"
  "-Dseatrush.seed=-3865490037925065736"` (the first sequence of that master seed, worked out with
  `jshell`) printed its 30 steps and passed, as `-3420672401481487697`, the first of the 22:06:32
  run's master seed, did at 22:07:32. A failing seed reproduces its failure, now also when a step
  throws: on a copy of the fixed code whose sale lets the `DuplicateKeyException` through
  (22:08:56), the failure named sequence seed `5326470777419697798`, step 21 (a sale refused by
  `tickets_one_per_buyer`), and `-Dseatrush.seed=5326470777419697798` failed again at step 21
  (22:09:14). (On 04320c2: master seed `-7983386038576522067`; the rerun of
  `-6304027253085244745`, 21:09:54; and on the broken hold copy below,
  `-Dseatrush.seed=-4546764910051725061` failed again at step 7, 21:01:27.)
- `SeatServiceTests` (25, in that run), among them: a ticket planted on a free seat makes the real
  sale fail on `tickets_one_per_seat`, roll back (the seat stays held) and count
  `secondTicketsRefused` 1, which the check reports; a race decided by PostgreSQL's row lock (the
  test waits until `pg_stat_activity` shows the update waiting for a lock) and a race by start
  time; the deadlock of freeing inside the hold's transaction (exactly one of the two holds failed,
  with SQLSTATE `40P01`) and both holds succeeding through the service; since the review, the
  sweep skipping a seat that another transaction keeps locked, which the next sweep frees.
- Mutation runs after the review, 22:07:53 to 22:09:27, on copies of the fixed `engine/`, the
  sweep without its show filters. Without both: the statement check failed at its violation
  assertion with two violations (the subquery and the outer statement), and `TwoShowsTests` found
  the normal show's holds freed at 20 s. Without the outer statement's: one violation (the outer
  statement, which uses `:now` through its state check), and the same `TwoShowsTests` failure.
  Without the subquery's: one violation (the subquery), and `TwoShowsTests` found the normal show's
  seats 1 and 2 still held after its own sweep at 120 s: in that copy the fast show's sweep locks
  every show's run-out holds, and the normal show's sweep skips locked seats. That last failure
  depends on timing; the statement check does not. The sale that lets the exception through: see
  Model above.
- Mutation runs on 04320c2, 21:07:35 to 21:08:47: copies of `engine/` in the scratchpad, each with
  one line of `SeatService` changed, tested with `-o -f <copy>\pom.xml` from the repository root
  and the same embedded PostgreSQL folder. (A first round at 20:58 to 20:59, on the code before the
  last changes, failed the same tests, with 22,773 and 622 CHECK refusals.)
  1. The sweep without `show_id = :showId`: `TwoShowsTests` failed (the normal show's held seats
     were freed) and the statement check failed (at its list of known statements, the review
     found; it now checks violations first).
  2. The hold without its state check: `SeatConcurrencyTests` failed for all 5 seeds ("A buyer's
     thread failed", caused each time by `seats_fields_match_status`; PostgreSQL logged 22,172 such
     refusals), `SeatModelTests` failed (sequence seed `-6056648053820736785`, step 9: the engine
     answered `Held` where the model answered `AlreadyHolding`), and 7 `SeatServiceTests` failed.
  3. The sale without `hold_id = :holdId`: `SeatConcurrencyTests` failed for all 5 seeds (the same
     CHECK, 684 refusals), `SeatModelTests` failed, and 1 `SeatServiceTests` failed.

  In copies 2 and 3 no crowd sale reached layer 2: the one `tickets_one_per_seat` refusal in each
  log is `SeatServiceTests`' own planted ticket.

### Review of M2 (2026-12-03): each problem reproduced, then fixed

The review re-ran every check from 21:13 to 21:36 on 04320c2 (all matched; it found no false
claim here) and failed M2 on item 1. Its three tests are valid and kept as written:
`ReviewHoldSweepDeadlockTests`, `ReviewSeatSweeperTests` and `ReviewShowFilterCheckTests`. Every
"before" below was run on the code of 04320c2 with those tests added, every "after" on the fixed
code; copies of `engine/` with one change were built from the scratchpad with `-f` from the
repository root. The tests written for the fixes were first run on the unfixed code (21:50:26 to
21:51:01), where each failed as noted.

1. A hold could deadlock with its show's sweep (must-fix). A hold's update keeps the lock of the
   seat it asks for while it waits in `seats_one_hold_per_buyer` for whatever transaction is
   changing the buyer's own held seat; the sweep, a many-row update, kept the seats it had freed
   while it waited for the next one's lock. So the sentence M2 had added to `ARCHITECTURE.md` 6.3,
   that a hold "waits for at most one row lock and keeps none while it waits", was false. Before
   (21:43:41 to 21:44:00): `ReviewHoldSweepDeadlockTests` failed. PostgreSQL logged "deadlock
   detected" between the hold and the sweep and aborted the sweep (`hold -> AlreadyHolding[];
   sweep -> threw PessimisticLockingFailureException, SQLSTATE 40P01`); in the review's three runs
   it had aborted the hold, so `hold()` threw. Fix: the sweep takes its rows with `FOR UPDATE SKIP
   LOCKED`, so it never waits for a lock and leaves a locked seat to the next sweep, and its outer
   statement checks the state again (6.3 says why that changes nothing, and what it adds). The
   review's candidate wrote the subquery as `IN (...)`. With that, every check passed (the clean
   verify at 21:55:19), but its plan put the subquery on the inner side of a nested loop, which
   runs again for each outer row, so it became an array (`= ANY (ARRAY(...))`, an `InitPlan` that
   runs once; "Found in M2"). 6.3 now says what a hold can wait for, and why no deadlock can form.
   The fix's test,
   `SeatServiceTests.theSweepSkipsASeatAnotherTransactionHasLockedAndTheNextSweepFreesIt`
   (another transaction keeps seat 1 locked; the sweep must return seat 2 within 10 s, and the
   next one seat 1), failed before with a `TimeoutException`, the sweep waiting for seat 1. After:
   the review's
   test passed 6 runs out of 6 on the final code (22:05:29; in the clean verifies at 22:06:32 and
   22:14:00; 3 alone, 22:09:34 to 22:10:13), and 5 out of 5 with `IN (...)` before that
   (21:53:11, 21:55:19, and 3 alone from 22:01:29 to 22:02:08). Each printed `hold -> Held[...
   seatId=3 ...]; sweep -> freed [1, 3]`.
2. The sweeper's thread ended on an `Error`. Before (21:43:41 to 21:44:00):
   `ReviewSeatSweeperTests` failed ("sweeps tried after the failed one": 1, expected 2), and the
   log had `Exception in thread "sweeper-..." java.lang.ExceptionInInitializerError`. Fix:
   `SeatSweeper` catches `Throwable` around each sweep, and counts and logs it as it did
   exceptions; only `close()` ends the thread. The fix's test,
   `SeatSweeperTests.aSweepThatFailsWithAnErrorIsCountedAndRepeatedASecondLater` (a
   `NoClassDefFoundError`, then `failures()` 1 and the next sweep at 2,000 ms of show time), failed
   before ("Not reached within 10 s": `failures()` stayed 0). After: both pass.
3. The statement check let one `UNION` branch's filter cover another branch's `:now`. Before
   (21:43:41 to 21:44:00): `ReviewShowFilterCheckTests` failed (no scope reported). Fix:
   `ShowFilterCheck` also ends a scope at `UNION`, `INTERSECT` and `EXCEPT` (whole words, directly
   in a scope, not inside plain brackets) and at `;`. The fix's tests in `ShowFilterCheckTests`:
   each set operation, a `UNION` inside a subquery, two statements in one literal, and cases that
   must pass (both branches filtered, branches in brackets of their own, names such as `union_id`).
   Before, the set-operation test and the `;` test failed ("Expected size: 1 but was: 0"); the
   others passed. The review's nit: its copy of mutation 1 failed the check at the list of known
   statements (line 42), which any change of their text fails, not at the violation assertion
   (line 44). The test now asserts that there are no violations first, and the mutation runs after
   the fix failed there (line 47, Verified in M2). No statement had a set operation, so D10 held
   throughout.
4. A model sequence that threw named no seed. Before (21:46:59 to 21:47:17, a copy of 04320c2
   whose sale rethrows the `DuplicateKeyException`): "model: master seed -8188746600566053777",
   then `java.lang.AssertionError: A sequence failed`, caused by a `DuplicateKeyException` on
   `tickets_one_per_buyer`, and no sequence seed. Fix: whatever fails in a sequence is reported as
   its failure (`SequenceFailure`), with its seed and its steps: a step that throws, with the
   step's own line; anything else in the sequence; a show that could not be set up. The fix's
   test, `SeatModelTests.aSequenceInWhichTheEngineThrowsNamesItsSeedAndItsSteps` (seed 42, an
   engine whose every step throws), failed before ("Expecting actual throwable to be an instance of:
   java.lang.AssertionError but was: java.lang.IllegalStateException"). After, it prints "Sequence
   seed 42 (rerun it with -Dseatrush.seed=42), step 1 threw java.lang.IllegalStateException: ...",
   and the same sale copy made from the fixed code named a seed that failed again at the same step
   when rerun (Verified in M2).

### Found in M2, for later sessions

- Changed after the 21:00 run, before the recorded one: the ticket insert's show time is
  `:issuedAtMs`, not `:now`, and the statement check lost its exception for `INSERT ... VALUES`, so
  "every statement that uses `:now` filters on `show_id`" holds without one; the deadlock test was
  added; the sweeper sets its last sweep's time before its count (a test reading both could see
  the old time); messages and comments.
- PostgreSQL logs each statement it refuses (unique violations, the CHECK, the deadlock test's
  `40P01`) as an `ERROR:` line, which zonky passes on at INFO. In a green run they are the tests at
  work.
- Surefire passes `-D` properties from the Maven command line to the forked test JVM
  (`-Dseatrush.seed` reached it). Quote them in Windows PowerShell.
- `RETURNING` gives rows in scan order, which is not fixed, so the sweep sorts the seats it freed.
- In the mutation runs, the seat CHECK constraint (`seats_fields_match_status`) refused writes that
  the design leaves to the conditional updates and to layer 2 (6.5). It does not stop a hold that
  overwrites another buyer's live hold; only the hold's state check does.
- For M3: `settle()` calls `SeatService.sell` inside its own transaction and catches
  `TicketRefusedException` outside it (the transaction has rolled back); its reason names the
  constraint, and `sell` has already counted `secondTicketsRefused`. `tickets.payment_id` has no
  foreign key yet. A release must also be refused while its hold has a payment in progress (6.3).
  Nothing that keeps a seat's lock may then wait for another seat's (6.3, "What a hold waits
  for"): `settle()` locks the payment row, then the one seat it sells.
- For M4: `SeatSettings.STANDARD` (2:00 holds, 10 extensions, a sweep every second) and
  `Hall.STANDARD` (18 rows of 24) are constants until `shared/show-settings.json`; `buyers.outcome`
  has no `CHECK` yet. Bot counters can use `LostAttempt` (the seat's status and holder as the
  attempt read them). Each show's sweeper must be closed when the show ends and when the engine
  stops (the tests close theirs). Releasing a show's open holds at its end is a many-row update like
  the sweep, so it must not wait for a seat's lock while it keeps others, or it can deadlock with a
  hold as the sweep did before the review (6.3, "What a hold waits for"): skip locked rows and
  repeat until none is left, or run it only once no hold can start (bots stopped, the visitor's
  requests refused). Stop the sweeper first all the same.
- For M5: the outcome types map to Section 5's codes; `HoldExpired` from extend or release also
  covers a hold that is not the buyer's; `SoldOut` means no seat is free now (held seats may come
  back); an unknown seat throws `IllegalArgumentException` (`invalid_request`). The suggested seat
  is `SeatService.bestFreeSeat`.
- In the agent's Git Bash, `python3` waits on the Microsoft Store stub; use other tools.
- PostgreSQL aborted either side of the hold and sweep deadlock: the hold in the review's three
  runs, the sweep in the reproduction here (21:43). A deadlock test should fail on either, as
  `ReviewHoldSweepDeadlockTests` does.
- The sweep's plan, from the `EXPLAIN` that `ReviewHoldSweepDeadlockTests` prints. With the
  subquery as `IN (...)`: a nested-loop semi join with the subquery, under `LockRows`, on the
  inner side; at 21:53:11 (no outer state check yet) with a `Materialize` node above it, at
  21:55:19 without one, and a nested loop runs its inner side again for each outer row (read from
  the plan, not measured). As `= ANY (ARRAY(...))` (22:05:29 on): `InitPlan 1` under `LockRows`,
  and the update is one index scan of `seats_one_hold_per_buyer` filtered by
  `seat_id = ANY ((InitPlan 1).col1)`. Plans for a test's three rows say nothing about a full
  hall's; the array form runs once whatever the plan.
- Surefire's `-Dtest` takes `Class#method` patterns with `*`, several separated by commas, for
  example `"-Dtest=SeatServiceTests#theSweepSkips*,ShowFilterCheckTests"` (quoted in PowerShell).
- In the agent's Bash tool, `grep -c $'\r' <file>` reported every line of files with LF endings
  only as holding a CR; `tr -cd '\r' < <file> | wc -c` (0) and `git ls-files --eol` (`w/lf`) gave
  the right answer.

### Verified (M1)

All of M1's results come from runs on 2026-12-03 (times in +08:00) on this Windows 11 machine,
from Windows PowerShell 5.1 after `. .\scripts\env.ps1`. They describe this machine, not
production. The checks were run again on the code as fixed after the first review (18:42 to
18:44) and after the second (19:37 to 19:40); where a result changed, the earlier ones are given
too.

- JDK (17:06): `powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\setup-jdk.ps1`.
  The Adoptium API redirected to `OpenJDK25U-jdk_x64_windows_hotspot_25.0.5.1_2.zip`, build
  25.0.5.1+2 (the build the research saw), 141,295,462 bytes. The setup log
  (`.tools/jdk-download-20261203-170634/setup-jdk.log`) shows the published SHA-256 (from the
  `.sha256.txt`) and the one `Get-FileHash` computed, both
  `849d380ab0a64d9098e7d3a2de28beb73841c3b255c8284f019ccd8748c5eb5b`, and "SHA-256 match".
  Installed at `.tools/jdk-25`. The log was read again at 18:42 and 19:37 (the JDK was not
  downloaded again).
- `java -version` (18:42 and 19:37, as before): `openjdk version "25.0.5.1" 2026-11-17 LTS`,
  `OpenJDK Runtime Environment Temurin-25.0.5.1+2 (build 25.0.5.1+2-LTS)`.
- `.\mvnw.cmd -v` (18:42 and 19:37, as before): `Apache Maven 3.10.2
  (61b8bc355f4c4325463c22aa9afe4e7811a290f8)`, `Java version: 25.0.5.1, vendor: Eclipse
  Adoptium`. The wrapper is 3.3.4, script-only; its `mvnw` and `mvnw.cmd` match Maven Central's
  `maven-wrapper-distribution-3.3.4-only-script.zip` (line endings aside), whose SHA-1 matched
  Central's. It checks the Maven zip against
  `distributionSha256Sum` `7d69999d218e025cf1c14691ba748a09706e47999bd505009403cef9d757c2df`,
  computed from a download whose SHA-1 and SHA-512 matched the ones Central publishes (Central
  publishes no SHA-256 for it).
- Versions resolved (`.\mvnw.cmd -B -pl engine dependency:list -DincludeScope=test`): Spring Boot
  4.2.0, Spring Framework 7.1.0, Tomcat 11.0.27, HikariCP 7.1.0, Flyway 12.11.0, PostgreSQL JDBC
  42.7.14, JUnit 6.1.3, Testcontainers 2.0.5, zonky embedded-postgres 2.2.2 with binaries 18.7.0,
  native-maven-plugin 1.1.18. Run again offline at 18:44, and at 19:31 with debug output (second
  review, item 4): the same library versions (those listings have no plugins). The tests now also
  use JSpecify 1.0.1 (`@Nullable`), which Spring brings.
- `.\mvnw.cmd -B clean verify`, started 19:38:05: BUILD SUCCESS, 23 tests, 0 failures. Maven's
  "Total time: 14.689 s", 16.18 s wall clock (`Measure-Command`); inside it, zonky's initdb took
  4.240 s and the server start ("postmaster startup finished in") 0.637 s. Both connection pools
  shut down (19:38:20.569 to .608) before PostgreSQL's fast shutdown (.634); no "terminating
  connection" line, and no `postgres` process left. The tests are those listed in the next item,
  plus the second review's three in `DevEngineApplicationTests` (now 6) and one in
  `RunDatabaseTests` (now 2), with the same results (`SELECT version()` and Flyway's line, as
  below).
- `.\mvnw.cmd -B verify`, started 18:42:35 with `engine/target` deleted first: BUILD SUCCESS, 19
  tests, 0 failures. `EngineApplicationTests`: the context loads; `SELECT version()` returned
  `PostgreSQL 18.7 on x86_64-windows, compiled by msvc-19.44.35229, 64-bit`; `server_encoding`
  is UTF8; Flyway logged "Successfully applied 1 migration to schema "public", now at version
  v1", its history holds V1 and nothing else, and V1's table has its row. `ManagementPortTests`
  (random ports, on the shipped management settings): health `UP` on the management port, with
  no details, and readiness `200`; `/actuator/health` `404` on the API port; `/actuator` (the
  links page), info, env, beans, configprops, metrics, loggers, threaddump and heapdump `404` on
  the management port. `ShippedSettingsTests`: `server.port` 8080, `management.server.port` 8081,
  exposure `health`, health details `never`, discovery off. The other 10 tests
  (`DevEngineApplicationTests` 3, `RunDatabaseTests` 1, `TestDatabaseContextCustomizerFactoryTests`
  4, `ZonkyDatabaseTests` 2) start no database (see "Review of M1"). Run time: Maven's "Total
  time: 14.166 s", 15.66 s wall clock (`Measure-Command`). Inside it, zonky's initdb took 4.206 s
  and the server start 0.340 s. No "terminating connection due to administrator command" line, and
  no `postgres` process left. The PostgreSQL binaries now stay in `.tools/embedded-pg`, so this
  run did not unpack them; the run before the review (17:35:27: 7 tests, "Total time: 17.115 s",
  18.6 s wall clock, initdb 4.261 s, server start 0.685 s) did, so the times are not comparable.
- Dev engine (19:38:35): `.\mvnw.cmd -B spring-boot:test-run
  "-Dspring-boot.run.arguments=--server.port=18080"`, then a Node `fetch`:
  `http://localhost:8081/actuator/health` answered `200`
  `{"groups":["liveness","readiness"],"status":"UP"}` and the script printed `UP`;
  `http://localhost:18080/actuator/health` answered `404` (Spring's JSON error), and so did
  `http://localhost:8081/actuator`. Spring logged "Started EngineApplication in 2.205 seconds
  (process running for 8.064)": this Windows machine, JVM; the process time includes starting the
  embedded PostgreSQL. (Earlier: 18:43:31, 2.095 seconds, process 7.237; 17:36:07, 2.189 seconds,
  process 7.534.) Stopped with Ctrl+C at 19:38:57.736 (the method under "Found in M1"): both
  Tomcats shut down gracefully (57.739 to 57.792), the connection pool at 57.804, PostgreSQL got
  its fast shutdown at 57.834 and logged "server stopped" at 57.945 (its last lines reached the
  log), and at 19:38:58.893 no `postgres` process or dev engine JVM was left. (Earlier: Ctrl+C at
  18:43:51, the same order.)
- Not checked as written: `/actuator/health` on 8080 itself. The plain `.\mvnw.cmd -B
  spring-boot:test-run` (19:39:25, as at 17:23 and 18:43:08) stopped with "Web server failed to
  start. Port 8080 was already in use.", because another program on this machine listens on
  `127.0.0.1:8080` (the same process since 11:27), and it was not stopped. The engine then closed
  its connection pool and stopped its PostgreSQL ("server stopped"), and none was left.
- `git check-ignore .tools engine/target` (18:44 and 19:39) printed `.tools` and `engine/target`.
- zonky's Windows PostgreSQL 18 binaries run here (the Section 14 unknown is settled). The
  research's read-only check had found the Visual C++ 2013 runtime installed (`msvcr120.dll`,
  `msvcp120.dll`); whether the binaries need it was not tested.

### Review of M1 (2026-12-03): each problem reproduced, then fixed

Every "before" below was run on the code as first committed (7c5bd9a), every "after" on the fixed
code; copies of `engine/` with one change were built from the scratchpad with `-f`.

1. Flyway's repositories (text only). `flyway-parent-12.11.0.pom` declares `maven-central`,
   `repo.gradle.org`, `redshift` (an S3 bucket), `flyway-community-db-support` (GitHub Packages)
   and `MavenFeed` (a vendor feed): four besides Central, not two. Corrected under "Found in M1",
   in `ARCHITECTURE.md` Section 13 and in `.mvn/settings.xml`. What Maven contacted, from
   `.tools/m2/repository/.meta/resolver-status.properties`: at 17:12, before the mirror, it asked
   each of the four, and an `ossrh-snapshot` repository from `cyclonedx-core-java`'s POM, for its
   `.meta/prefixes.txt`; GitHub Packages and the vendor feed answered 401, the other three are
   recorded as not found. All 809 downloads recorded in the local repository came from Central.
   An offline debug run (`-o -X ... dependency:list`, 18:18) shows the mirror taking every
   repository the build declares, these included, to Central.
2. The port layout was not tested as shipped. Before (18:23): a copy without
   `management.server.port=8081` passed `ManagementPortTests` 3/3. Fix: that class no longer sets
   the management port itself (Boot's test support gives the management server a random port of
   its own only because the shipped settings give it one), and `ShippedSettingsTests` checks
   8080, 8081, `health` only, no details and no links page, as Spring resolves them. After
   (18:34): a copy of the fixed code without that line fails 3 of those 5 tests.
3. `clean verify` after a forced stop. Before (18:24 to 18:25): dev engine killed with
   `taskkill /T /F` (9 `postgres` left); `clean verify` failed with "Failed to delete
   ...\engine\target\embedded-pg\data-4290a628-..." and left that folder empty (no `epg-lock`, no
   `postmaster.pid`); a plain `verify` then passed 7/7 without stopping the leftover; the 9
   processes ended by themselves between 18:25:49 and 18:25:54. Fix: the embedded PostgreSQL's
   folder is `.tools/embedded-pg` (`engine/pom.xml`), which `mvn clean` does not touch. After
   (18:35): killed the same way (9 left), `clean verify` passed 16/16, logged "Stopping a
   PostgreSQL left behind in ...\.tools\embedded-pg\data-ccd8886d-...", and none was left.
   `ZonkyDatabaseTests.theServersLiveOutsideTheBuildDirectory` fails with the old folder (copy,
   18:38).
4. The `/actuator` links page. Before (18:24, dev engine): `:8081/actuator` answered `200` with
   links. Fix: `management.endpoints.web.discovery.enabled=false`; `ManagementPortTests` checks
   `/actuator`, and that check fails without the setting (copy, 18:48). After (18:35, 18:43):
   `404`. Left as it is: `/error` answers `200` (status 999)
   on 8081 and `500` on the API port; M3's port filter and M5's port tests own it.
5. A `@SpringBootTest` class without `@WithTestDatabase`. Before (18:23): such a class passed in a
   full run (8/8) and failed alone ("Failed to configure a DataSource"). Fix: Spring test
   contexts get the database from `TestDatabaseContextCustomizerFactory`, not from system
   properties, and that factory refuses such a class before its context is built. After (18:35):
   the class fails in a full run and alone, with "... is a @SpringBootTest without
   @WithTestDatabase ...". `TestDatabaseContextCustomizerFactoryTests` covers the refusal and the
   registration; its refusal test fails without the check (copy, 18:49).
6. PostgreSQL stopped before the cached Spring contexts closed. Before (18:22): `verify` logged 17
   "terminating connection due to administrator command" lines. Fix: the run's database
   (`RunDatabase`) closes the Spring contexts built on it, newest first, then stops PostgreSQL.
   After (18:33, 18:42): both connection pools shut down before PostgreSQL's fast shutdown, and no
   such line. `RunDatabaseTests` checks the order, and fails when the contexts are not closed
   first (copy, 18:49).
7. Robustness. (a) Before (18:26): `ZonkyDatabaseTests` stages a leftover with a folder that
   cannot be listed; an `UncheckedIOException` escaped the clean-up, which fails the start. Fix:
   the clean-up logs and goes on with the other leftovers, and finds `pg_ctl` in `PG-*/bin`
   without walking the data folders. (b) Before (18:27): a dev start failing with an Error
   (`-Dspring-boot.excludes=org.springframework.boot:spring-boot`, so `NoClassDefFoundError:
   org/springframework/boot/SpringApplication` after PostgreSQL was up) left 9 `postgres`. Fix:
   every step after the database starts is inside a `catch (Throwable)` that stops it. The first
   attempt (18:36:10) still left 9, because one step was outside the `try`; after (18:36:45):
   PostgreSQL stopped, none left. `DevEngineApplicationTests` fails with the old
   `catch (RuntimeException)` (copy, 18:38). (c) The dev engine's Javadoc stated Ctrl+C as tested
   when it was not; it now is (under "Found in M1"), by hand only, until the second review's
   item 1.
8. Privacy before the repo is public: see "Owner decisions before M7's first push". M15 and
   its row in `ARCHITECTURE.md` Section 13 were reworded to keep personal context out; `CLAUDE.md`
   is the owner's and was not changed.

### Second review of M1 (2026-12-03): reproduced, then fixed or recorded

The review re-ran every check from 18:53 to 19:13 (all matched) and added no `Review*` test.
Every "before" below was run on the code of 29a7e7d, every "after" on the fixed code; copies of
`engine/` with one change were built from the scratchpad with `-f` from the repository root.

1. Nothing tested that the dev engine stops PostgreSQL on Ctrl+C, and the test whose name said so
   (`...LeavesSpringsShutdownHookOn`) only checked the arguments. Before (19:28:42): a copy
   without the three `handlers.add/remove(stopDatabase)` lines passed the full `verify`, 19/19.
   Fix: `DevEngineApplication.start` takes Boot's shutdown handlers as a parameter (`main` passes
   `SpringApplication.getShutdownHandlers()`), and `DevEngineApplicationTests` runs them through a
   stand-in that keeps and runs them as Boot 4.2's `SpringApplicationShutdownHook` does (read in
   its bytecode: an identity set in the order added, run newest first after the contexts close, no
   adding or removing once the shutdown has begun). Three new tests: a normal shutdown stops the
   database; it stops before a handler added while the engine started (Boot's logging adds one);
   a shutdown while the engine starts stops it during the shutdown. The old test is now
   `theEngineGetsItsArgumentsAndTheDatabase`. The second registration is now added before the
   first is removed, so one is always in place. After (19:36): a copy without all three
   registration lines fails 3 tests; without the second registration, 1 (the logging order);
   without the first, 1 (the shutdown during the start). Ctrl+C by hand on the fixed code
   (19:38:57): Verified.
2. A second test run in one JVM failed. Before (19:29:20): a copy with a test that fails its first
   attempt on purpose, run with `"-Dtest=ReviewFlakyOnceTests"
   "-Dsurefire.rerunFailingTestsCount=1"`: the rerun started a second PostgreSQL (initdb 4.196 s),
   then failed with "LifecycleProcessor not initialized ..." on the first attempt's context:
   "Tests run: 2, Failures: 1, Errors: 1", BUILD FAILURE. Spring 7.1's test context cache, which
   lives as long as the JVM, restarts a cached context when it is used again, and `RunDatabase`
   had closed it. Fix: `RunDatabase.close()` also takes each context out of that cache
   (`DefaultCacheAwareContextLoaderDelegate.closeContext`, keyed by the `MergedContextConfiguration`
   that the customizer now passes). After (19:36:49), the same test on the fixed code: the first
   attempt failed and stopped its PostgreSQL, the rerun started a new one (initdb 4.550 s), built a
   new context and passed: "Flakes: 1", BUILD SUCCESS, no `postgres` left. The new
   `RunDatabaseTests` test fails without the line that takes the context out (copy, 19:35). The
   fail-once test is not in the build (it would fail every normal run), and reruns stay off: a
   rerun hides a failure.
3. The dev-engine check as written, on 8080, still cannot run: another program still listens on
   `127.0.0.1:8080` (19:39:25, Verified), and it was not stopped. Not a code problem; the check
   passes on 18080.
4. The Maven Central settings applied only through `env.ps1` (`MAVEN_ARGS`), so a run without it,
   such as M7's CI or M8a's image build, would skip the mirror. Before (19:30:01): with
   `MAVEN_ARGS` holding only the local repository, `.\mvnw.cmd -B -o -X -pl engine
   dependency:list -DincludeScope=test` logged that it read the user settings from
   `%USERPROFILE%\.m2\settings.xml` (no such file), no mirror to Central, and that it could not
   reach `repo.gradle.org`, `redshift`, `flyway-community-db-support`, `MavenFeed` and
   `ossrh-snapshot` in offline mode (online, Maven would have asked them). Fix: `.mvn/maven.config`
   passes `--settings=${maven.multiModuleProjectDirectory}/.mvn/settings.xml` to every Maven run
   of the repository; `env.ps1` no longer passes `-s`. After: the same command logged "Reading
   user settings from ...\SeatRush\.mvn\settings.xml", 17 "Using mirror central" lines (all five
   repositories among them) and nothing unreachable, from the root (19:31:47) and from `engine/`
   with `..\mvnw.cmd` (19:31:59). `%USERPROFILE%\.m2` still does not exist. Linux (CI) first runs
   it in M7.
5. The test database extension has no branch for an already-running database, which M7's native
   job (`./mvnw -PnativeTest test` with a `postgres:18` service) needs: `RunDatabase.start`
   accepts `zonky` and `testcontainers` and refuses anything else. Confirmed by reading it; not
   changed in M1, whose "Do" and "Done when" have no native job, and which has no GraalVM or Docker
   here to try one; which test classes run natively, and how zonky and Testcontainers stay out of
   the native image, are M7's design. Recorded in M7's "Do" and in `ARCHITECTURE.md` Section 12.

### Found in M1 (2026-12-03), for later sessions

- A new Windows PowerShell window here has the Restricted execution policy: run
  `Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass` in it (that window only) before
  `. .\scripts\env.ps1`.
- Flyway's parent POM (`flyway-parent-12.11.0`) declares four repositories besides Maven Central:
  Gradle's, an S3 bucket, GitHub Packages and a vendor feed (this line first said two). Maven
  asked each of them for a file, and GitHub Packages and the vendor feed answered 401, until
  `.mvn/settings.xml` mirrored everything to Maven Central ("Review of M1", item 1).
  `.mvn/maven.config` passes those settings to every Maven run (until the second review, only
  `env.ps1` did); `env.ps1` passes a local repository in `.tools/m2/repository`; nothing was
  written to `%USERPROFILE%\.m2`.
- Maven 3.10.2 reads `.mvn/maven.config` from the folder it takes as the project base (the first
  folder with a `.mvn/`, going up from the `-f` POM's folder or the current one; else the current
  one), one argument per line, skipping empty lines and `#` lines, and replaces `${...}` in
  option values with properties such as `maven.multiModuleProjectDirectory`, that base folder
  (read in its `MavenCli` and `mvn.cmd`; tried in the second review, item 4).
- Windows PowerShell 5.1 splits an unquoted argument such as `-Dsurefire.rerunFailingTestsCount=1`
  at the dot, and Maven then reported an unknown phase `.rerunFailingTestsCount=1` (19:29). Quote
  `-D` arguments that contain dots.
- Boot 4.2 serves the liveness and readiness groups under `/actuator/health` without a setting.
- Mockito attached its agent at run time, which JDK 25 warns that future JDKs will refuse.
  Surefire now loads it with `-javaagent`, as Mockito's documentation says. One harmless JVM
  notice remains in test runs: "Sharing is only supported for boot loader classes because
  bootstrap classpath has been appended".
- By default zonky put its data directory, and an empty `embedded-pg` folder, in the system temp
  folder. Both now live in `.tools/embedded-pg`, binaries included, so a clean build no longer
  unpacks them. Until the review they lived in `engine/target/embedded-pg`, where `mvn clean` could
  reach a running server's files ("Review of M1", item 3).
- Stopping the dev engine. Spring Boot's shutdown hook closes the engine, then stops PostgreSQL.
  Tested with a JVM that ended by itself (`--spring.main.web-application-type=none`: 17:34 with
  M1's first hook, 18:40 with the one of the first review) and with Ctrl+C (18:41 and 18:43, and
  19:38 with the second review's code): the connection pool shut down before PostgreSQL's fast
  shutdown, and none was left. Since the second review, `DevEngineApplicationTests` also checks
  the handler that stops PostgreSQL. A forced stop (`taskkill /T /F`) or closing the console
  window ends the JVM before the hook runs and leaves 9 `postgres` processes; the next test run or
  dev start stops them (`verify` at 17:32, `clean verify` at 18:35).
- Boot 4.2 adds its shutdown hook to the JVM only once `SpringApplication.run` has begun (read in
  `SpringApplicationShutdownHook`), so Ctrl+C while the dev engine's PostgreSQL is still starting
  would not stop it (not tried).
- Ctrl+C from the agent's shell. The processes it starts ignore Ctrl+C, so M1's first try had no
  effect. What worked: a launcher that calls `SetConsoleCtrlHandler(NULL, FALSE)` (child processes
  inherit Ctrl+C handling) and starts the dev engine with `Start-Process` in its own hidden console;
  then another process that calls `FreeConsole`, `AttachConsole(<pid of that cmd.exe>)`,
  `SetConsoleCtrlHandler(NULL, TRUE)` and `GenerateConsoleCtrlEvent(CTRL_C_EVENT, 0)`. `cmd.exe`
  then waits at "Terminate batch job (Y/N)?" and has to be closed.
- Spring Boot runs its shutdown handlers newest first, once its contexts are closed. Its logging
  adds one during the start, so a handler added before the start runs after logging has stopped:
  PostgreSQL's last lines were missing from the dev engine's log (18:38). The dev engine adds its
  PostgreSQL stop again once the engine is up (since the second review, before removing the first
  registration, so one is always in place).
- Spring Framework 7.1's test context cache restarts a cached context that is not running when a
  test class uses it again (read in `DefaultContextCache`). A closed context left in it fails with
  "LifecycleProcessor not initialized" ("Second review of M1", item 2).
- `-Dseatrush.test.db=testcontainers` reaches the Testcontainers branch: Testcontainers 2.0.5
  stopped with "Could not find a valid Docker environment", as expected with no Docker here (17:32,
  and again at 18:49 and 19:39 after each review's fixes, with no embedded PostgreSQL started).
  Its first real run is in CI (M7).
- The root `pom.xml` declares `spring-boot-maven-plugin`, skipped, because a goal given by prefix
  from the root also runs on the aggregator. Without it, `spring-boot:test-run` ran the dev engine
  and then failed on the root with "No plugin found for prefix 'spring-boot'" (17:34). M8a's
  `native:compile` from the root needs the same or `-pl engine` (`ARCHITECTURE.md` Section 9).
- In the agent's shell, `cmd /c` needs `.\mvnw.cmd`, not `mvnw.cmd`
  (`NoDefaultCurrentDirectoryInExePath` is set).
- zonky embedded-postgres 2.2.3 is on Maven Central (its metadata was updated 2026-11-21). M1 used
  2.2.2, as planned; 2.2.3 was not evaluated.

### Checked in Cloudflare's docs on 3 Dec 2026 (reading only, nothing run)

- `ctx.container.start()`: presets `lite` (the default), `basic`, `standard-1` to `standard-4`,
  or a custom `{ vcpu, memoryMib, diskMb }` in which `memoryMib` and `diskMb` must be positive
  integers; nothing is said about `vcpu`.
- A pending `monitor()` keeps the Durable Object in memory until the container exits or for up to
  15 minutes; it rejects with an `exitCode` on a non-zero exit.
- With `setInactivityTimeout()` set, any request the Durable Object handles keeps the container
  running; nothing documents which source address the container sees for `getTcpPort()` traffic.
- Only the first `get()` of an object honours `locationHint`, and objects don't move.
- An alarm handler that keeps throwing is retried up to 6 times, then not again until the next
  `setAlarm()`; `getAlarm()` returns null when none is set.
- Spend limits cover Workers and Durable Objects (not Containers), can block or only alert, apply
  account-wide per billing period, and can be passed before the block takes effect.
- `images.<name>.build_context` defaults to the Dockerfile's folder; `compatibility_date` is
  required; `observability.logs.invocation_logs: false` turns invocation logs off (kept 7 days on
  Workers Paid).
- Prices: Worker requests $0.30 per million past 10 million; Durable Object duration billed on
  128 MB with 400,000 GB-s included, then $12.50 per million GB-s; alarms count as requests;
  container egress 1 TB included in North America and Europe, 500 GB elsewhere; the Containers
  pricing page states nothing about registry storage.

### Settled by the design (the old "Next steps")

- Build and deploy route from this Docker-less machine: GitHub Actions with
  `cloudflare/wrangler-action@v4`, approved by the owner per deploy (D28). Not Workers Builds.
  (Since 2026-12-09 deploys need no approval: "The rest, re-planned".)
- Cloudflare Containers: `durable_object` scheduling policy, one container whose Durable Object is
  created with a location hint, `basic` instance, an idle stop decided from the engine's report, a
  daily budget of about 3 hours, a 45-minute uptime drain, and prices and worst cases at full CPU
  (D2 to D4, D22 to D24, D35, Section 10). (Since 2026-12-09 the budget is 45 minutes, so that
  nothing is spent past the $5 plan: "The rest, re-planned".)
- Java stack: Java 25, Spring Boot 4.2.0, Maven Wrapper, PostgreSQL 18 inside the container,
  native image, tests on real PostgreSQL without Docker here (D1, D5 to D11, D29).
- Payments: one `settle()` for the bank's answer, the retry, the callback and the reconciler; void
  tombstones; Pretend Bank on its own loopback port and pool (D13, D36, D37, 6.4).
- Account: Workers Paid has been active since 2026-09-06 (CLAUDE.md), so the old step "ask the
  owner to upgrade" is gone. The Workers AI audit was done on 2026-12-03 (CLAUDE.md). Whether
  another app on the account uses Containers or Durable Object duration, which would share the
  included amounts, is checked in M9.
- The game: `ARCHITECTURE.md` Section 15 and Appendix A (copy deck).

### Owner decisions before M9's deploy (made 2026-12-09)

- How request floods are bounded (`ARCHITECTURE.md` Section 10), now that nothing may be spent
  past the $5 plan: blocking spending limits on Workers and on Durable Objects at the smallest
  amount Cloudflare accepts ($0.01 a month each; they count only use past the included amounts),
  and a $1 budget alert for the whole account, since spending limits do not cover Containers yet
  (Cloudflare's billing docs, read 2026-12-09). A Workers block stops every Worker script on the
  account until the next billing period or a change of the limit, though static assets still
  serve; a Durable Objects block refuses new requests to every Durable Object. The owner sets them
  in the Cloudflare dashboard before the first deploy. Not chosen: a separate Cloudflare account
  (another $5 plan), alerts only, or limits at a catastrophe level such as $25.
- The Durable Object's location hint: `apac` (D35). It cannot be changed later without renaming
  the object.

### Owner decisions before M7's first push (from the M1 review; made 2026-12-09)

- The local commits carried this machine's git identity, whose email address is not a GitHub
  noreply address; a push makes it public. Decided: the noreply address. Before the first push,
  every commit's author and committer email was rewritten to it and every commit ID cited in the
  files and messages replaced by its new one (Status, 2026-12-09); the repository's own git
  config uses it from now on. Agents still do not change the git identity or rewrite history.
- `CLAUDE.md` (Decisions by the owner) described the first-time visitor in words that the review
  counted as personal context. Decided: reworded to "a first-time, non-technical visitor", in
  every commit, by the same rewrite. At the owner's request, the examples in the rule "Keep
  personal context out of tracked files" were reworded too, in every commit, by a second pass.
  Agents still do not edit `CLAUDE.md`.

## Milestones

Each milestone is meant to fit one session. At the end of each:

- Move what was verified into Status, with the commands run, the numbers and their dates.
- Update `ARCHITECTURE.md` where a measurement or a finding changes a decision, and say why.
- Never fabricate, round up or hand-edit a number. If something was not run, say so.
- Ask the owner before any spend beyond the approved plan (none past the $5 plan), creating or
  publishing a repo, adding or changing secrets, force pushes, and any public deploy other than
  Seat Rush's own (CLAUDE.md). Owner actions are listed in the milestone or step that needs them.
- Run Java builds from PowerShell after `. .\scripts\env.ps1`. Write files with LF endings.
  Nothing from `.private/` goes into a tracked file.

### M1. Portable JDK and a Spring Boot skeleton that builds and tests here

Built and checked 2026-12-03, then reviewed twice and fixed the same day (Status). One check is
left: `/actuator/health` answering `404` on 8080 itself, once no other program holds that port.

Do:

- `scripts/setup-jdk.ps1`: download the Temurin 25 Windows x64 JDK zip through the Adoptium API
  (`https://api.adoptium.net/v3/binary/latest/25/ga/windows/x64/jdk/hotspot/normal/eclipse`) into
  a new, empty folder under `.tools/`, check it with `Get-FileHash` against the published
  `.sha256.txt`, then extract it. The research saw build 25.0.5.1+2 (141,295,462 bytes, SHA-256
  `849d380ab0a64d9098e7d3a2de28beb73841c3b255c8284f019ccd8748c5eb5b`); if a newer build is served,
  record what was installed.
- `scripts/env.ps1`: sets `JAVA_HOME`, `PATH` and `MAVEN_USER_HOME=.tools/m2` for the session.
- Generate the engine with Spring Initializr: `type=maven-project`, `javaVersion=25`,
  `bootVersion=4.2.0`, groupId `dev.seatrush`, artifactId `engine`, dependencies `web, jdbc,
  flyway, postgresql, actuator, validation, testcontainers, native`. The request carries only
  these neutral names. Put it in `engine/`, add a root aggregator `pom.xml`, and the Maven Wrapper
  (3.3.4, script-only) at the root, pinned to Maven 3.10.2.
- Add `flyway-database-postgresql`; in test scope, zonky `embedded-postgres` 2.2.2 with
  `embedded-postgres-binaries-bom` pinned to PostgreSQL 18.x (18.7.0 was the latest seen).
- A JUnit 6 extension that starts one embedded PostgreSQL 18 per run, selected by
  `-Dseatrush.test.db=zonky` (the default). The `testcontainers` branch is written now and first
  run in CI (M7).
- `V1__baseline.sql` with one table, so Flyway runs.
- The management server on its own port from the start: `management.server.port=8081`, exposing
  only `health` (D37).
- A dev app in `src/test` for `.\mvnw.cmd spring-boot:test-run` (zonky PostgreSQL plus the engine on
  ports 8080 and 8081).
- `.gitattributes`: LF for everything except `*.cmd` (CRLF, so `mvnw.cmd` runs in cmd).

Done when:

- `java -version` (after `env.ps1`) reports Temurin 25, and the setup log shows the computed and
  published SHA-256 matching.
- `.\mvnw.cmd -v` reports Maven 3.10.2 and Java 25.
- `.\mvnw.cmd -B verify` passes in PowerShell with at least: the context loads; `SELECT version()`
  starts with `PostgreSQL 18`; Flyway applied V1. The run time is recorded.
- With `spring-boot:test-run` running, a Node `fetch` of `http://localhost:8081/actuator/health`
  prints `UP`, and the same path on 8080 answers `404`. The Spring log's "Started ... in N
  seconds" is recorded, labelled "this Windows machine, JVM".
- `git check-ignore .tools engine/target` prints both.

### M2. Seats, holds and tickets: "never sold twice"

Built and checked 2026-12-03, then reviewed and fixed the same day (Status, "Verified in M2",
"Review of M2").

Do: migration V2 (`shows`, `buyers` with `admission_seq`, `seats` with `best_rank` and the partial
unique index, `tickets`); `ShowClock` with a manual clock for tests; `SeatService` (hold, hold with
the next-best fallback, extend, release, sweep, and the sale step that `settle()` will call in M3)
with the exact statements of `ARCHITECTURE.md` 6.3 and 6.5, every statement that uses `:now`
filtered on `show_id`; a per-show sweeper that catches its own exceptions; the race and
taken-seat classification; the seat part of the end-of-show check (`secondTicketsRefused`,
`seatLedgerMismatches`, and `seatsWithTwoTickets` for the broken path); the test-only broken
booking path.

Done when:

- `.\mvnw.cmd -B verify` is green.
- The concurrency test (5,000 virtual threads, 100 seats, random holds, expiries and sales) runs
  with 5 seeds and prints, per seed, `races`, `triedTakenSeats`, `secondTicketsRefused=0`,
  `seatLedgerMismatches=0` and `seatsWithTwoTickets=0`.
- The two-show test passes: two shows whose clocks differ (one fast-forwarded 8 times), and each
  sweeper frees only its own show's expired holds and emits changes only into its own stream.
- The statement check passes: every SQL statement that uses `:now` also filters on `show_id`, and
  the check fails on a planted statement without it.
- The checker-must-fail test passes: the broken path produces seats with two tickets, and the check
  reports them.
- The seeded randomized model test runs at least 1,000 sequences; `-Dseatrush.seed=N` reruns one
  (shown once in the session).

### M3. Payments and Pretend Bank: "charged once"

Built and checked 2026-12-03 to 2026-12-04, then reviewed twice and fixed on 2026-12-04 (Status,
"Verified in M3", "Review of M3", "Second review of M3", "Found in M3"). One check is left:
`/bank/*` answering `404` on 8080 itself, once no other program holds that port.

Do:

- Pretend Bank on a second connector bound to `127.0.0.1:8090`, with its own DataSource (3
  connections) and schema `bank`: charges by key, the `answer-late` scenario, the outbox (two
  copies of each event, the first due 2 s after the answer or 10 s after a late answer, refund
  events sometimes first), refunds, the payer query for `chargeCount`, and void as a tombstone
  insert (`ARCHITECTURE.md` 6.4).
- A local-port filter: 8080 serves `/api/v1/**` only, 8090 the bank and callback routes only.
- `payments` (partial `UNIQUE (hold_id) WHERE status <> 'CANCELLED'`), `payment_events`,
  `refunds`, `idempotency_records` (`in_progress`, `retryable`, `done`, `claimed_until`).
- `RestClient` with connect 1 s and read 4 s, and the assertion that no bank call runs inside a
  transaction.
- `settle()`, `cancel()` and the payment flow of 6.4, with `staged` and `settledBy`; the
  reconciler (a lease in one short transaction, bank calls outside it, `@Retryable`); the money
  invariants of 6.6 (`chargedTwice`, `chargesWithoutTicketOrRefund`, `ticketsWithoutOneCharge`).

Done when tests show:

- a late bank answer then a retry with the same key: one charge, `recoveredFromTimeout: true`,
  `settledBy: "retry"`, and the retry never meets `409 request_in_progress`;
- each order of 6.4 ends with one ticket and one charge, and the slower path returns the same
  ticket: the callback before the timeout, between the timeout and the retry, and after the retry;
  the reconciler before the retry; the retry and the reconciler at the same moment;
- a void racing a late charge, in both orders: either the charge is settled, or there is no charge
  and the payment is `CANCELLED`, never a charge with neither ticket nor refund; a retry after
  `CANCELLED` makes a new payment for the hold and charges once;
- duplicate callbacks: one capture; a refund event before its charge event: correct final state;
- a capture after the hold was lost: `REFUNDED`, exactly one refund, and `409 hold_expired` with
  `refund.status: "refunded"`;
- the same key twice at once: one result plus `409 request_in_progress`; the same key with a
  different body: `422`;
- a payment the bank never saw: voided, then `CANCELLED`;
- a bank call made inside a transaction fails the assertion;
- `/bank/*` answers `404` on port 8080, and port 8090 accepts connections on `127.0.0.1` only.

And a seeded fault-injection run of 1,000 payments (10% late answers, duplicate and reordered
callbacks, the reconciler stopped mid-step and rerun) prints charges, tickets and refunds with
`chargedTwice=0`, `chargesWithoutTicketOrRefund=0` and `ticketsWithoutOneCharge=0`.

### M4. Queue, gate, show clock, estimate and bots (in-process)

Built and checked 2026-12-04, then reviewed twice and fixed the same day; a third review passed it
the same day, and its three minor problems were fixed and checked again on 2026-12-06; M6's sixth
review (2026-12-07) also covered those changes, and its minor problem in them (the conductor's look
sentences) was fixed and checked again on 2026-12-09 (Status, "Verified in M4", "Review of M4",
"Second review of M4", "Third review of M4", "Found in M4", and "Sixth review of M6"). Away,
quiet, the show cap and one show per visitor are M5's, as its "Do" says.

Do: `shared/show-settings.json` (seats, bots, waiting, gate rate, choosing cap, speed-up, hold and
turn lengths, extensions, away limit, price, bot think times, staged timeout share, bank timeouts,
callback delays, show caps); the clock's speed change; waiting room and shuffle; the gate (a held
seat whose hold has run out counts as free; `admission_seq` written per admission); estimates with
`estimateBasis` and the rate-0 case; the wait log with the fast-forward flag; turns; bots as virtual
threads with seeded plans and the 1 s seat snapshot; the scheduler parallelism set explicitly; the
full `result` of 6.6, with out-of-order admissions recomputed in SQL.

From M3's review: `ARCHITECTURE.md` Section 12 promises payments in two tests that do not run any
yet. The concurrency test (`SeatConcurrencyTests`) and the model test (`SeatModelTests`) sell
through stand-in payment rows, and M3's fault-injection run gives each payment a show of its own,
so no test runs real payments for many buyers in one show. Make the concurrency test's buyers pay
through `PaymentService` (some staged, some retrying with the same key), and add its checks
(captured payments equal tickets, and the three money counts of `MoneyCheck`); give the model test
pay, callback and reconcile steps.

From M3's second review: writing `admission_seq` (or `place`) locks the buyer's row `FOR UPDATE`
until the transaction commits, and a hold, pay request or sale of that buyer waits for it while
keeping its seat's lock (`ARCHITECTURE.md` 6.3, `BuyerRowLockTests`). So an admission transaction
must not wait for a seat's lock or a payment's; keep admissions in short transactions of their own.
And since `chargedTwice` now counts buyers with two or more net charges, the `result` reports
`chargesWithoutTicketOrRefund` as well.

Done when:

- the shuffle test (10,000 shuffles from a fixed master seed, which it prints; chi-squared, p above
  0.01) passes; admission order equals queue order; fast-forward keeps the order; estimate cases
  pass, a rate of 0 included (no estimate, and the buyer is marked in the wait log);
- a seeded in-process show, with the visitor driven by the test, completes and prints its `result`:
  sold, `secondTicketsRefused 0`, `seatLedgerMismatches 0`, `chargedTwice 0`,
  `chargesWithoutTicketOrRefund 0` (added after M3's second review), `ticketsWithoutOneCharge 0`,
  `outOfOrderAdmissions 0` (from the SQL check), estimate errors with fast-forwarded waits apart,
  `durationWallMs` and `durationShowMs`; plus wall time and peak heap on this machine;
- the concurrency test, its buyers paying through `PaymentService`, prints per seed captured
  payments and tickets (equal) and `chargedTwice=0`, `chargesWithoutTicketOrRefund=0`,
  `ticketsWithoutOneCharge=0`, and the model test's sequences include pay, callback and reconcile
  steps (from M3's review).

### M5. HTTP API v1, the management port and a full show over HTTP

Built and checked 2026-12-04 (Status, "Verified in M5", "Found in M5"), then reviewed twice and
fixed the same day ("Review of M5", "Second review of M5"). One check could not run as written:
`node scripts/play.mjs http://localhost:8080` ran against the dev engine on 18080, because another
program still holds `127.0.0.1:8080`; rerun it on 8080 when the port is free.

Do: the endpoints, payloads and error codes of `ARCHITECTURE.md` Section 5 (problem details,
idempotency on every `POST` under `/shows`, HMAC buyer tokens with nothing stored, `/state` with
cursor and `nextPollMs`, `/away`, `fallback: "next_best"`, `staged`, `settledBy`, `chargeCount`
from the bank, `X-Visitor`, `X-Engine-Api`); the engine report `/actuator/engine` on port 8081;
the load-test crowd routes under the `loadtest` profile only (`POST /test/crowds`,
`POST /test/crowds/{showId}/buyers`, slow polls), fixed now so the API contract covers M13; show
limits (2 at once, one per visitor with `replaced`, bots stop at 3:00, quiet after 60 s or after
3 minutes away, 30-minute ceiling); quiet logging, with the remote address of the first API request
logged once per start; `shared/state.example.json`; `scripts/play.mjs`, a Node script that plays
one visitor's whole show, staged timeout and retry included, against any base URL (sending
`X-Visitor` and `X-Engine-Api` itself when it talks to the engine directly).

Done when:

- contract tests cover every endpoint and every engine error code in Section 5's table, and the
  crowd routes answer `404` without the profile;
- port tests pass: `/bank/*` and `/actuator/*` answer `404` on 8080, `/api/*` answers `404` on 8081
  and 8090, and the management port exposes only `health` and `engine`;
- `node scripts/play.mjs http://localhost:8080` against `spring-boot:test-run` prints the ticket,
  `chargeCount: 1`, `recoveredFromTimeout: true`, `settledBy: "retry"`, and a result with
  `secondTicketsRefused 0`, `chargedTwice 0`, `checkComplete true`;
- a third concurrent show (a third `X-Visitor`) gets `503 server_full`; a second show from the same
  visitor ends the first as `replaced`; a show left without polls ends as `quiet`; a show sent
  `away` survives 2 minutes without polls, with its hold's remaining time unchanged;
- the engine report shows `runningShows` and `idleForMs` changing as shows start and end;
- the log of a full show has no per-request lines and no IPs, tokens, keys or visitor hashes
  (checked with a search of the log).

### M6. Worker and Durable Object, run locally

Built and checked 2026-12-04, then reviewed twice, fixed and checked again 2026-12-05; a third
review passed it, and the one should-fix and three minor it left open were fixed and checked again
the same day; a fourth review passed it too, and its two should-fix and three minor were fixed and
checked again on 2026-12-06; a fifth review passed it, and its two should-fix and two minor were
fixed and checked again the same day; a sixth review (2026-12-07), which also covered M4's changes
of 2026-12-06, passed it, and its one should-fix and one minor were fixed and checked again on
2026-12-09; a seventh review of those fixes passed it the same day, with three minor problems in
the text, closed the same day, before M7's first push (Status, "Verified in M6", "Review
of M6", "Second review of M6", "Third review of M6", "Fourth review of M6", "Fifth review of M6",
"Sixth review of M6", "Seventh review of M6", "Found in M6"). One check
could not run as written: the play runs through `wrangler dev` used the dev engine's API on 18080
(management on 8081), because another program holds `127.0.0.1:8080`; rerun it with the engine on
8080 when the port is free (the dev config's `ENGINE_URL` already points there). In the three
re-runs of 2026-12-05, the two of 2026-12-06 and the one of 2026-12-09 port 8080 did not answer,
but they kept 18080, since that program may take its port again. The dry run needs Docker: M9's
deploy from CI first validates the `containers` block.

First run `npx wrangler dev --help` and record whether a switch turns containers off, then check
that `wrangler dev` can reach `localhost:8080` and `localhost:8081`.

Do: `worker/` (TypeScript, wrangler v4 through npm): routing table; method, size and `Origin`
checks answered in the Worker; the header allowlist; IPv6 keyed by its /64; the salted hash with
the day's salt fetched once per isolate; Rate Limiting bindings. `EngineHost` with SQLite (awake
intervals and the budget, wakes, show-less wakes, salt, hourly counts and daily show time per
visitor); the stub made in one function with the name and the location hint (D2, D35); the alarm
in `try`/`finally`, re-armed by any request that finds it missing; the idle stop from the engine
report (5 minutes, 2 after a show-less wake, 10 with no show request whatever the report says, 3
failed reports); the budget closing at 2 h 50 min and stopping at 3 h; the 45-minute uptime drain;
`monitor()`; the stats copy; `/status`, `/wake` and `/engine/stats`. One container-port interface
with two transports (`ctx.container` on ports 8080 and 8081, and HTTP to `ENGINE_URL` and
`ENGINE_MGMT_URL` for dev). The `_headers` template and its generator; `wrangler.jsonc` (with
`compatibility_date`, `build_context: "."` and invocation logs off) and `wrangler.dev.jsonc`;
Vitest tests. Set `limits.cpu_ms` from measured use.

Done when:

- `npm test` is green, including: the constant name and the location hint, made in one function;
  production `frame-ancestors` is exactly `'self'` plus the portfolio origin; each idle-stop
  decision above from fake engine reports; an open engineer view polling `/engine/stats` and
  `/status` for 10 simulated minutes does not keep the engine awake; an alarm handler that throws
  still leaves the next alarm set, and a request re-arms a missing one; the budget worked out from
  intervals with no alarm running, closing at 2 h 50 min and stopping at 3 h; the rollover at
  00:00 UTC; the uptime drain; the hourly and daily visitor limits; the show-less wake cap; IPv6
  /64 keys; the forwarded request carries no `CF-Connecting-IP`, `X-Forwarded-For` or `cf` data; a
  foreign `Origin` is refused with `403` without a Durable Object call;
- with the engine on 8080 and 8081 and `npx wrangler dev -c wrangler.dev.jsonc`, `node
  scripts/play.mjs http://localhost:8787` completes a show through Worker, Durable Object and
  engine;
- a Node script prints the headers of `/` from `wrangler dev`, CSP included;
- what `npx wrangler deploy --dry-run` says about the production config is recorded (it may need
  Docker; if so, M9's CI deploy validates it).

### M7. GitHub repo and CI

Built and checked 2026-12-09, with no separate review planned (Status, "Verified in M7"). CI is
green on `main`: https://github.com/CheePheng/SeatRush/actions/runs/48277947635 (3559840). The
first run, https://github.com/CheePheng/SeatRush/actions/runs/48274762859 (439103f), failed on a
test that needed a folder a fresh clone lacks, fixed in 3559840. The owner dropped `native.yml`
(below). Maven prints no "Downloading from" lines in CI (`setup-java` passes `-ntp`), so the
check that every download came from `central` reads Maven's `_remote.repositories` records
instead.

Owner, before this session (done 2026-12-09: the empty public repo `CheePheng/SeatRush`, set as
`origin`; the MIT licence; the first push confirmed):

- Create the GitHub repo, public if possible (free 4-CPU, 16 GB runners, and required reviewers on
  environments with GitHub Free), tell the session its name, and confirm the first push.
- Choose the licence.

Do: remote and first push; `ci.yml` (engine `./mvnw -B verify -Dseatrush.test.db=testcontainers`
with Java 25 from `setup-java`; Worker tests; game build once it exists); actions pinned to commit
SHAs; a short README with no numbers yet (a first one went in on 2026-12-09, before the first
push); `REPO_URL` for the engineer view's code links.

Dropped by the owner on 2026-12-09, to keep the project simple: `native.yml` (`./mvnw -PnativeTest
test` with GraalVM Community 25 and a `postgres:18` service, weekly and on `pom.xml` changes), which
was planned so that native-only failures would show up early, and with it the test database branch
that only it needed (below). The native image is first checked when the container image is built,
in Step 2 of "The rest, re-planned" (below).

From M1's second review: the native job needs a test database branch for its already-running
`postgres:18` service (a URL and credentials given to the run, and a `close()` that leaves the
service alone), since `RunDatabase.start` knows only `zonky` and `testcontainers`; decide which
test classes run natively and keep zonky and Testcontainers out of that image (dropped with
`native.yml`, above). Leave Surefire's `rerunFailingTestsCount` off (a rerun hides a failure).
`.mvn/maven.config` gives every run the Maven Central settings; check in the first CI log that
every "Downloading from" line names `central`.

From M5's review: `verify` also runs Failsafe's `PackagedJarIT`, which starts the packaged jar with
`java -jar` against the run's test database (on Testcontainers in CI, the jar reaches the
container's mapped port); check in the first CI log that it ran. The log checker has tests of its
own, run with Node and no Maven: `node --test "scripts/tests/*.test.mjs"` (Node 26 takes a pattern
there, not a folder); CI runs them too.

Done when:

- CI is green on `main`; the run URL is recorded here;
- the CI log shows the engine tests ran on Testcontainers `postgres:18`, with the same test count
  as locally;
- dropped with `native.yml` (above): "`native.yml` has run once by hand; if it failed, its failures
  (reflection hints for row mapping, `@Retryable` proxies, Flyway resources, the management port,
  the second connector, and Jackson on the bank's HTTP payloads, which Spring's AOT step left
  without hints: `BankClient.ChargeBody`, `BankCharge`, `BankRefund`, `BankClient.PayerCharges`,
  `PretendBankOutbox.Event`, and the bank controller's `ResponseEntity<?>` bodies `RefundAnswer`
  and `BankProblem`; "Review of M3", item 7) are recorded here and fixed before M8a". Those are
  first looked for when the container image is built;
- `git ls-files` lists no `.env*`, `.dev.vars`, `.tools/` or `.private/` path.

### The rest, re-planned (2026-12-09)

After M7 the owner asked for a simpler plan, as Seat Rush is a showcase for their portfolio, and
for it to cost nothing past the $5 Workers Paid plan. What is left becomes three steps, each one
builder session that runs its own checks, with no separate review. The milestones below keep their
"Do" and "Done when" lists except where this section says otherwise; where they differ, this
section wins. `ARCHITECTURE.md` (D24, D28, Section 10) is brought in line in Step 2, with the code.

- Step 2, the container image and the first deploy: M8a and M9 together.
  - Owner, before the first deploy: the spending limits and the budget alert ("Owner decisions
    before M9's deploy", above); a Cloudflare API token for this account only, with Account >
    Workers Scripts > Edit and Account > Containers > Edit, and the account ID, as the repository
    secrets `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID`. No `production` environment and
    no required reviewer: deploys need no approval.
  - The image: the native one if it builds and plays its smoke-test show within a few CI runs,
    else the JVM one; D5 records which and why. M8b is dropped, so the start-up and memory come
    from what M9 records on Cloudflare. Dropped with it: M8a's "let workflows write contents" (CI
    commits nothing) and "`native.yml` is green" (`native.yml` was dropped in M7).
  - The deploy runs in GitHub Actions on pushes to `main` that change what is deployed, after the
    tests pass, so a session deploys with `git push` alone (`workflow_dispatch` stays for the
    owner); with the secrets missing, it says so and passes. Sessions have no Cloudflare login,
    so whatever needs the account (`wrangler deploy`, `wrangler containers ...`) runs in that
    workflow, which prints what it shows as notices.
  - Nothing spent past the $5 plan: the daily awake budget becomes 45 minutes, closing to new
    shows at 40 (45 minutes plus the 70 s stop lag, 31 times, is 23.9 hours a month, inside the
    25 hours that the plan's included memory and CPU cover for one `basic` instance at full CPU);
    `basic` only (if it runs short, record it and ask the owner, since a larger size needs a
    smaller budget); the deploy's test show counts against the budget like a visitor's.
- Step 3, the game: M10 and M11 together, with a short "How it works" panel (a few plain
  sentences and the proof numbers from the show's own result) in place of M12's "For engineers"
  view, which is dropped. The invented names (Pocket Thunder, Ninefold Hall, Pretend Bank, coins)
  stay unless the owner changes them when shown the first screens.
- Step 4, live and on the portfolio: M14 and M15. M13's load test is dropped, and with it every
  load-test number (the page and the README publish none). M14's live check and recorded show
  run inside the daily budget.
- Seat Rush's own deploys and normal pushes to `main` (never forced) need no asking (`CLAUDE.md`).
  The billing page is the owner's to read (M9, M14): no session can see it.

### M8a. Container images build and run

Owner, before this session: in the repo's Actions settings, let workflows write contents, so CI
can commit measured results.

Do: a root `.dockerignore`; `scripts/build-image.sh` (repository root as context, the command
wrangler will use); `engine/Dockerfile` (stages `native-build`, `jvm`, final; base images pinned by
digest); `entrypoint.sh` under `tini`, starting PostgreSQL through `gosu` and stopping the engine
before PostgreSQL; PostgreSQL settings (`dynamic_shared_memory_type=mmap`,
`synchronous_commit=off`, small memory); `image.yml` building both images through the script, with
the smoke test and port checks. The build stage copies `.mvn/` whole: its `maven.config` is what
gives `./mvnw` the Maven Central settings there (M1's second review).

Done when:

- `image.yml` is green, and its smoke test plays one show in the final image (`play.mjs` result in
  the log);
- inside the final image: PID 1 is `tini`, PostgreSQL runs as `postgres`,
  `SHOW dynamic_shared_memory_type` says `mmap`, `SHOW synchronous_commit` says `off`, the port
  checks pass, and `docker stop` ends both processes within 10 s (log);
- `native.yml` is green;
- the base image digests are recorded in `ARCHITECTURE.md` Section 9.

### M8b. Start-up and capacity measurement (D5)

Do: a measurement script run by `image.yml`: 5 starts of each image under `docker run --cpus=0.25
--memory=1g`, start to first ready answer on the management port, peak memory, Flyway time, and
how many shows run at once with the 95th-percentile hold time under 100 ms; a JFR recording of one
show in the JVM image, checked for `jdk.VirtualThreadPinned` events.

Done when:

- `results/startup/<date>-<commit>.json` is committed by the workflow, with both images' numbers,
  the run URL and the runner details;
- `ARCHITECTURE.md` D5 and D15 are updated with the measured medians, peak memory and shows that
  fit, and say which image is deployed; the scheduler parallelism and PostgreSQL memory settings
  are set from the numbers;
- the pinning events found are recorded (none expected).

### M9. First deploy: a placeholder page and the API

Owner, before this session:

- Create a Cloudflare API token for this account only, with Account > Workers Scripts > Edit and
  Account > Containers > Edit.
- Create the GitHub environment `production` with yourself as required reviewer, and add the
  secrets `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` to it.
- Set Cloudflare budget alerts at $1 and $3, and make the request-flood decision under "Open owner
  decisions" above (blocking spend limits recommended).
- Confirm the Durable Object's location hint (`apac` unless another region suits the expected
  visitors better).
- Approve the deploy run, and the one test show (`play: true`) it plays.

Do: `deploy.yml` (with the cleanup that keeps the two newest engine images); a placeholder page
("Seat Rush is being built", same headers); `scripts/check-live.mjs`.

Done when:

- the deploy run is green; `wrangler containers list` shows the app, and any other container apps
  on the account are recorded (they share the included amounts); `wrangler containers images list`
  shows at most two engine images;
- `check-live.mjs` passes: the CSP carries the portfolio in `frame-ancestors`, `/api/v1/status`
  says asleep, a `POST` from a foreign `Origin` gets `403`;
- the Durable Object's `hostColo` (from `/status`) is recorded and lies in the hinted region; if it
  does not, the constant name changes and the deploy repeats (only the budget table is lost, and
  the old object's container stops on its own timeout);
- the test show completes on Cloudflare, and these are recorded with the date: wake time (start to
  ready) for 3 wakes, `availableProcessors`, the GC chosen, peak memory and CPU from the metrics,
  the instance type, the public URL, the remote address the engine saw for Durable Object traffic,
  and the first-wake checks (PID 1, the PostgreSQL user, the `/dev/shm` size, the PostgreSQL
  settings);
- with the engineer view left open on the result screen, `wrangler containers instances` shows
  nothing running within 7 minutes of the show ending; a wake that starts no show is stopped
  within 4 minutes; both stop times are recorded;
- a search of the dashboard logs for the tester's IP address finds nothing (the result is recorded
  without the address);
- if the median wake is over 10 s or memory runs short, the fallback size is tried and measured,
  and D4, the daily budget for that size and Section 10 are updated together;
- the account's Durable Object duration from other apps is recorded (all share 400,000 GB-s);
- the next day, the billing page shows the Containers usage, and it is recorded here.

### M10. Game, part 1: first screen, waking, waiting room, queue

Owner, during this session: approve the invented names (Pocket Thunder, Ninefold Hall, Pretend
Bank, coins) and the look, from the first-screen screenshots. They live in one copy file, so a
later change is cheap.

Do: `game/` (Vite, TypeScript, Preact); self-hosted font subsets; the copy file from Appendix A;
the hall drawing (SVG); the first screen, waking, waiting room, doors open and queue with Skip
(focus moves to the queue heading before Skip hides); the early-wake rule (portfolio referrer or
first tap or key press); the polling client (once a second, seat states applied at once, movement
replayed a second behind); `away` when hidden and `leave` on `pagehide`, both with `keepalive`;
every focus move with `preventScroll`; reduced motion; a cross-origin frame harness on port 5174
with the portfolio's sandbox attributes.

Before the polling client, settle a protocol gap from M5's third review (item 2): a poll sent before
`away` but handled after it ends the pause, since the engine takes every `GET /state` as the page
coming back. Choose an explicit back signal or a sequence number on polls that the away carries;
either changes the engine, and the Worker's allowlist if it adds a header.

Done when:

- screenshots at 390x844, 844x390 and 1440x900 of the first screen, waking and queue, in normal
  and reduced motion, inside the cross-origin frame, are taken and checked by eye;
- the first screen renders with the engine stopped (screenshot);
- the browser checks report no console errors and no CSP violations;
- the network log shows no wake from the page opened on its own until a tap, and one wake 1 s after
  the first screen inside the harness (allowed as the portfolio's stand-in in dev builds only);
- focus moves inside the frame do not scroll the harness page;
- the gzipped JS size is recorded;
- the tabular-figures check and the crowd-strip decision at 390 px are recorded in Section 15;
- Tab reaches the switch and the main button, with the focus ring visible.

### M11. Game, part 2: seat, hold, pay, timeout, ticket, result

Do: the map with blocks and the seat grid; the suggested seat with its next-best fallback; the hold
sheet with its timer and More time; paying, the staged and unstaged timeout copy, Try again, and
the copy for each `settledBy`; refund states (`refunded`, `will_refund`); the ticket and the result
stub; the problem screens (lost connection, show ended while away, replaced, server full and
restarting with their automatic retry, hourly and daily limits, closed for today, stopped at the
time limit, sold out, turn or hold ran out); the recorded-show player, hidden until a recording
exists; the screen-reader status region and page titles.

Done when:

- a browser check plays the whole flow at 390x844 against the local stack (`wrangler dev` plus the
  engine), once by keyboard only and once by pointer, and ends with the ticket and the result lines
  from the server;
- each problem screen is reached through dev settings or test hooks, and screenshotted;
- the player plays a local fixture under the recording banner (no fixture ships);
- hiding the page for 90 s mid-hold and showing it again finds the hold still yours, with the same
  time left;
- a reduced-motion run completes with no animation;
- after 5 play-tests, the feel numbers (360 waiting, 12 a second, 8 times) are tuned in
  `shared/show-settings.json`, and the chosen values and the measured show lengths (from the result
  JSON) are recorded.

### M12. The "For engineers" view

Do: the switch and `#engineers`; a `<dialog>` under 960 px and a side column above; every section
of Appendix A, fed by `/state`, `/engine/stats` (the Durable Object's copy), `/status` and the
committed results files; each proof number linked to the test that shows it can be non-zero on a
broken path; code links built from `REPO_URL`.

Done when:

- screenshots show it working with the engine asleep and during a live local show; "Updated N
  seconds ago" ticks; live polling stops while the tab is hidden and whenever the visitor has no
  running show (network log);
- a test renders it from fixtures and confirms every number comes from a server field, a settings
  value or a results file;
- Escape closes the dialog and focus returns to the switch.

### M13. Load test

Do: the `loadtest/` module using crowd shows; `load-test.yml`, building through
`scripts/build-image.sh` and running the engine under `--cpus=0.25 --memory=1g`; the results JSON
(image and base digests, the engine's limits, booking and polling latencies apart); the README
table generator; the Tomcat connection settings (read Boot 4.2's property reference for the
defaults first).

Done when:

- one run (its size set from M8b's capacity numbers; the plan is 2,000 buyers for 432 seats) is
  committed by the workflow with its run URL, the README table is regenerated from it, and the
  invariants are reported as measured;
- the engineer view shows it after a rebuild, with the machine and the limits beside the numbers;
- if an invariant fails, the result is still committed and shown as it is, and the bug becomes the
  next milestone. A run is never repeated to hide a result.

### M14. Production deploy and live checks

Owner, before this session: approve the production deploy, a short live capacity check (a few
scripted shows at once), and recording one live show for the replay (cents at most).

Done when:

- the game is live; `check-live.mjs` passes; the page's "usually wakes in about N seconds" shows
  the Durable Object's measured median, with its date;
- the capacity check runs its shows from parallel GitHub jobs, since one address can only have one
  show; a show ended as `replaced` means two jobs shared an address, and the check says so. It
  gives the 95th-percentile hold time with N shows at once on the live instance, and the show cap
  and D15 are set from it;
- `deploy.yml` with `record: true` records one live show into `results/replays/<date>.json`, and
  the closed, full and failed-wake screens offer it;
- on a real phone, locking the screen mid-hold and coming back within 2 minutes finds the hold
  still yours;
- a week later, the billing page's Containers, Workers and Durable Objects usage (requests and
  duration) is recorded and compared with `ARCHITECTURE.md` Section 10, including any Rate Limiting
  charge.

### M15. Portfolio entry

Work happens in `../WebsiteShowcase` under its own CLAUDE.md and skills.

Owner: approve the entry text and the portfolio deploy, and try the game on your own phone.

Done when:

- `integrations/seat-rush/meta.ts` and `thumb.jpg` (a static thumbnail, so the listing never wakes
  the engine) are added, and the portfolio's own build and checks pass. Seat Rush is listed under
  Integrations only, never in the Website showcase library, whose cards load live previews on hover
  and would wake the engine;
- inside the portfolio's viewer, at desktop size and in phone mode (390x844), the game plays to
  the ticket (screenshots), with no frame or CSP errors; the viewer's reload button, pressed twice
  mid-show, never leads to `server_full`;
- every claim made about Seat Rush outside this repository, the portfolio entry included, is
  backed by a recorded result in this file.

## Later (not planned)

- "Save ticket" (downloads are allowed in the portfolio's viewer).
- A "Break it" show with one protection switched off, to show the failure it prevents.
- Durable show history in an outside database (Neon Free in Singapore was the researched option;
  it needs the owner's approval and a secret).
- Faster wakes with CRaC, if Cloudflare Containers ever supports checkpoint and restore (container
  snapshots keep only the disk).
- Deploy the image CI tested, by digest (`images.engine.image`), instead of rebuilding it in
  `deploy.yml`.
