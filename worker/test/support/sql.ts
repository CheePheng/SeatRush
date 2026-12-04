// A Durable Object's `ctx.storage.sql` over Node's own SQLite (node:sqlite), so the statements of
// host-store.ts run in the tests as they are: `exec(query, ...bindings)` with a cursor's `toArray()` and
// `one()`. Like the platform's, values come back as numbers, strings and nulls.

import { DatabaseSync } from "node:sqlite";

export interface TestSql {
  exec(query: string, ...bindings: unknown[]): { toArray(): Record<string, unknown>[]; one(): Record<string, unknown> };
  readonly databaseSize: number;
  /** Test helper: plain rows of a query. */
  rows(query: string, ...bindings: unknown[]): Record<string, unknown>[];
  /** Makes every later statement throw, until called with false (a broken storage). */
  failing(on: boolean): void;
}

export function sqlStorage(): TestSql {
  const db = new DatabaseSync(":memory:");
  let fail = false;
  const run = (query: string, bindings: unknown[]): Record<string, unknown>[] => {
    if (fail) throw new Error("storage failed (test)");
    const statement = db.prepare(query);
    return statement.all(...(bindings as (string | number | null)[])).map((row) => ({ ...row }));
  };
  return {
    exec(query, ...bindings) {
      const rows = run(query, bindings);
      return {
        toArray: () => rows,
        one: () => {
          if (rows.length !== 1) throw new Error(`expected one row, got ${rows.length}`);
          return rows[0] as Record<string, unknown>;
        },
      };
    },
    get databaseSize() {
      return 0;
    },
    rows(query, ...bindings) {
      return run(query, bindings);
    },
    failing(on) {
      fail = on;
    },
  };
}
