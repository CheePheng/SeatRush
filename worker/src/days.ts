// UTC days (D24, D25): the awake budget, the show-less wakes, the visitor's show time and the salt all
// roll over at 00:00 UTC.

const DAY_MS = 86_400_000;

/** The UTC day of a time, as `YYYY-MM-DD`. */
export function utcDay(ms: number): string {
  return new Date(ms).toISOString().slice(0, 10);
}

/** 00:00 UTC of the day that contains `ms`. */
export function dayStartMs(ms: number): number {
  return Math.floor(ms / DAY_MS) * DAY_MS;
}

/** 00:00 UTC of the next day: when a closed box office and the daily limits open again. */
export function nextDayStartMs(ms: number): number {
  return dayStartMs(ms) + DAY_MS;
}

/** The part of [start, end) that falls on the UTC day of `now`, up to `now`. */
export function overlapToday(startMs: number, endMs: number, now: number): number {
  const from = Math.max(startMs, dayStartMs(now));
  const to = Math.min(endMs, now);
  return Math.max(0, to - from);
}
