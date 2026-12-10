// A small seeded random number generator (SplitMix32), so one seed gives one set of plans, as the
// engine's seeded SplittableRandom does. Streams are split from a seed by mixing in a stream number.

export type Random = () => number;

export function splitmix32(seed: number): Random {
  let state = seed >>> 0;
  return () => {
    state = (state + 0x9e3779b9) >>> 0;
    let z = state;
    z = Math.imul(z ^ (z >>> 16), 0x85ebca6b) >>> 0;
    z = Math.imul(z ^ (z >>> 13), 0xc2b2ae35) >>> 0;
    z = (z ^ (z >>> 16)) >>> 0;
    return z / 4294967296;
  };
}

/** A stream of its own for each use (the shuffle, each bot's plan), from the show's seed. */
export function stream(seed: number, n: number): Random {
  const mix = splitmix32((seed ^ Math.imul(n + 1, 0x27d4eb2d)) >>> 0);
  return splitmix32(Math.floor(mix() * 4294967296));
}

/** A whole number from min to max, both included. */
export function between(random: Random, min: number, max: number): number {
  return min + Math.floor(random() * (max - min + 1));
}

/** Fisher-Yates, in place. */
export function shuffle<T>(items: T[], random: Random): T[] {
  for (let i = items.length - 1; i > 0; i--) {
    const j = Math.floor(random() * (i + 1));
    const a = items[i] as T;
    items[i] = items[j] as T;
    items[j] = a;
  }
  return items;
}
