// Tests for shared/repo.ts, the repository address behind the engineer view's code links:
// node --test "scripts/tests/*.test.mjs" (Node 26 imports the TypeScript file as it is).

import { test } from "node:test";
import assert from "node:assert/strict";
import { REPO_URL } from "../../shared/repo.ts";

test("REPO_URL is a GitHub repository's address, with nothing after the repository's name", () => {
  assert.match(REPO_URL, /^https:\/\/github\.com\/[A-Za-z0-9-]+\/[A-Za-z0-9._-]+$/);
  // A link built as `${REPO_URL}/blob/...` breaks on either of these.
  assert.ok(!REPO_URL.endsWith(".git"), REPO_URL);
  assert.ok(!REPO_URL.endsWith("/"), REPO_URL);
});
