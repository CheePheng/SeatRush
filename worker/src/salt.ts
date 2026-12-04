// The day's salt, fetched from the Durable Object once per isolate and kept for the rest of its UTC day
// (D25, Section 11). The Durable Object makes a new random salt for each day and keeps no old one, so a
// visitor's hash cannot be linked across days. Requests that arrive while the first fetch runs share it.

import { utcDay } from "./days";
import { engineStub, type EngineBinding } from "./engine-stub";
import { importSalt } from "./visitor";

interface Cached {
  readonly day: string;
  readonly key: Promise<CryptoKey>;
}

let cached: Cached | null = null;

/** The HMAC key of today's salt (UTC), from this isolate's copy if it has one. */
export function daySaltKey(env: EngineBinding, now: number = Date.now()): Promise<CryptoKey> {
  const day = utcDay(now);
  if (cached !== null && cached.day === day) return cached.key;
  const key = engineStub(env).daySalt().then((answer) => {
    // A fetch that crossed 00:00 UTC got the Durable Object's other day: use it once, keep none.
    if (answer.day !== day && cached === entry) cached = null;
    return importSalt(answer.salt);
  });
  const entry: Cached = { day, key };
  cached = entry;
  // A failed fetch is not kept: the next request asks again.
  key.catch(() => {
    if (cached === entry) cached = null;
  });
  return key;
}

/** Forgets this isolate's copy (tests: a new isolate). */
export function forgetDaySalt(): void {
  cached = null;
}
