import assert from "node:assert/strict";
import { test } from "node:test";
import { parseSmokeShow, problemsWith } from "../ci-show.mjs";

// The notice's text as check-image.sh wrote it on run 48505355788 (2026-12-10).
const NOTICE = `scripts/play.mjs played one whole show in the image (exit 0):
play: POST /shows -> 201 in 40 ms: show e2bdf18e-3d5c-4790-bd04-58ed04b8d48f, seed 278627, settings v1, phase doors
play: ticket XEC-A8: row A seat 8, Front left; chargeCount 1, recoveredFromTimeout true, settledBy retry, retryFoundCharge true
play: 33 polls; 863 seat changes and 444 admissions seen in the stream
play: result {"endReason":"sold_out","seats":432,"sold":432,"durationWallMs":31349,"durationShowMs":44412,"secondTicketsRefused":0,"seatLedgerMismatches":0,"chargedTwice":0,"chargesWithoutTicketOrRefund":0,"ticketsWithoutOneCharge":0,"refunds":0,"triedTakenSeats":83,"races":0,"paymentsRetried":36,"outOfOrderAdmissions":0,"yourWait":{"estimateMs":14750,"actualMs":14977,"skipped":true},"estimateError":{"buyers":1,"medianAbsMs":16,"p90AbsMs":16,"fastForwarded":{"buyers":443,"medianAbsMs":227,"p90AbsMs":261},"noEstimate":0},"checkComplete":true}
play: ok chargedTwice 0`;

test("reads the seed and the result's numbers from the notice", () => {
  const show = parseSmokeShow(NOTICE);
  assert.equal(show.seed, 278627);
  assert.equal(show.sold, 432);
  assert.equal(show.seats, 432);
  assert.equal(show.durationWallMs, 31349);
  assert.equal(show.paymentsRetried, 36);
  assert.equal(show.checkComplete, true);
  assert.equal("yourWait" in show, false);
  assert.equal(show.fastForwarded, true);
  assert.deepEqual(problemsWith(show), []);
});

test("refuses a notice without a result line or a seed", () => {
  assert.throws(() => parseSmokeShow(NOTICE.replace(/^play: result .*$/m, "")), /no 'play: result' line/);
  assert.throws(() => parseSmokeShow(NOTICE.replace("seed 278627, ", "")), /no seed/);
  assert.throws(() => parseSmokeShow(NOTICE.replace('"races":0,', "")), /no races/);
});

test("won't publish a show with a double charge, a second ticket or an unfinished check", () => {
  const show = parseSmokeShow(NOTICE);
  assert.deepEqual(problemsWith({ ...show, chargedTwice: 1 }), ["chargedTwice is 1"]);
  assert.deepEqual(problemsWith({ ...show, secondTicketsRefused: 2 }), ["secondTicketsRefused is 2"]);
  assert.deepEqual(problemsWith({ ...show, checkComplete: false }), ["the end-of-show check didn't finish"]);
});
