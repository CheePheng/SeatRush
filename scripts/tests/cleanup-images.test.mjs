// Tests for the choices in scripts/cleanup-images.mjs: node --test "scripts/tests/*.test.mjs". The registry and
// wrangler calls run only in the deploy workflow.

import { test } from "node:test";
import assert from "node:assert/strict";
import { imagesToDelete, jsonFrom, passwordFrom, tagInUse } from "../cleanup-images.mjs";

const at = (iso) => Date.parse(iso);

test("keeps the two newest images by build time and deletes the rest", () => {
  const images = [
    { tag: "aaaaaaaaaaaa", createdMs: at("2026-12-09T10:00:00Z") },
    { tag: "bbbbbbbbbbbb", createdMs: at("2026-12-09T12:00:00Z") },
    { tag: "cccccccccccc", createdMs: at("2026-12-09T09:00:00Z") },
    { tag: "dddddddddddd", createdMs: at("2026-12-09T11:00:00Z") },
  ];
  assert.deepEqual(imagesToDelete(images, "bbbbbbbbbbbb"), ["aaaaaaaaaaaa", "cccccccccccc"]);
  assert.deepEqual(imagesToDelete(images.slice(0, 2), "bbbbbbbbbbbb"), []);
  assert.deepEqual(imagesToDelete([], null), []);
});

test("never deletes the image the app runs, or one whose build time is unknown", () => {
  const images = [
    { tag: "old000000000", createdMs: at("2026-12-01T00:00:00Z") },
    { tag: "new111111111", createdMs: at("2026-12-09T00:00:00Z") },
    { tag: "new222222222", createdMs: at("2026-12-08T00:00:00Z") },
    { tag: "unknown00000", createdMs: Number.NaN },
  ];
  assert.deepEqual(imagesToDelete(images, "old000000000"), []);
  assert.deepEqual(imagesToDelete(images, null), ["old000000000"]);
});

test("reads wrangler's JSON after any lines before it, and the app's image tag", () => {
  assert.deepEqual(jsonFrom("a warning line\n[\n  { \"name\": \"seat-rush-engine\", \"tags\": [\"x\"] }\n]\n"),
    [{ name: "seat-rush-engine", tags: ["x"] }]);
  assert.throws(() => jsonFrom("nothing here"));
  const apps = [{ name: "other", image: "registry.cloudflare.com/acct/other:1" },
    { name: "seat-rush-enginehost", image: "registry.cloudflare.com/acct/seat-rush-engine:0123456789ab" }];
  assert.equal(tagInUse(apps), "0123456789ab");
  assert.equal(tagInUse([{ name: "other", image: "registry.cloudflare.com/acct/other:1" }]), null);
});

test("reads the registry password, and never quotes wrangler's output in its error", () => {
  assert.equal(passwordFrom("{\n  \"username\": \"v1\",\n  \"password\": \"s3cret-pass\"\n}\n"), "s3cret-pass");
  for (const output of ["s3cret-pass\n", "{ \"username\": \"v1\" }\n", "{ \"password\": \"\" }\n"]) {
    assert.throws(() => passwordFrom(output), (error) => !error.message.includes("s3cret") && /no registry/.test(error.message));
  }
});
