// Where each seat of Ninefold Hall is drawn: 18 rows curving round the stage, fanning out towards the
// back, with an aisle between the left, centre and right blocks and a wider gap between the front,
// middle and back blocks. Units are the drawing's own (a 1000-wide view box).

import type { Hall } from "../model/hall";

export const VIEW_W = 1000;
const CX = 500;
const CY = -430;
const R0 = 600;
const ROW_GAP = 21;
const BLOCK_GAP = 16;
const SLOTS = 26; // 24 seats and two aisles
const SLOT_ANGLE = 0.0365;

export interface SeatPoint {
  x: number;
  y: number;
  r: number;
}

function radius(row: number): number {
  return R0 + row * ROW_GAP + (row >= 6 ? BLOCK_GAP : 0) + (row >= 12 ? BLOCK_GAP : 0);
}

function slot(number: number, perRow: number): number {
  const third = perRow / 3;
  return number - 1 + (number > third ? 1 : 0) + (number > 2 * third ? 1 : 0);
}

function angle(slotIndex: number): number {
  return (slotIndex - (SLOTS - 1) / 2) * SLOT_ANGLE;
}

export function seatPoints(hall: Hall): SeatPoint[] {
  const points: SeatPoint[] = [{ x: 0, y: 0, r: 0 }];
  for (let id = 1; id <= hall.count; id++) {
    const row = Math.floor((id - 1) / hall.perRow);
    const number = ((id - 1) % hall.perRow) + 1;
    const a = angle(slot(number, hall.perRow));
    const rad = radius(row);
    points.push({ x: CX + rad * Math.sin(a), y: CY + rad * Math.cos(a), r: 6.2 + row * 0.16 });
  }
  return points;
}

/** The outline of a block (an annular sector), for its hit area and focus ring. */
export function blockPath(block: number, pad = 0): string {
  const depth = Math.floor(block / 3);
  const side = block % 3;
  const r1 = radius(depth * 6) - ROW_GAP / 2 - 2 - pad;
  const r2 = radius(depth * 6 + 5) + ROW_GAP / 2 + 2 + pad;
  const first = side * 9; // slots 0-7, 9-16, 18-25
  const a1 = angle(first) - SLOT_ANGLE / 2 - 0.004 - pad / r1;
  const a2 = angle(first + 7) + SLOT_ANGLE / 2 + 0.004 + pad / r1;
  const p = (r: number, a: number) => `${(CX + r * Math.sin(a)).toFixed(1)} ${(CY + r * Math.cos(a)).toFixed(1)}`;
  // Angles grow to the right (x = sin), and y = cos, so going from a1 to a2 sweeps counter-clockwise on screen.
  return `M${p(r1, a1)} A${r1} ${r1} 0 0 0 ${p(r1, a2)} L${p(r2, a2)} A${r2} ${r2} 0 0 1 ${p(r2, a1)} Z`;
}

/** The stage: a band in front of row A. */
export function stagePath(): string {
  const r1 = R0 - 78;
  const r2 = R0 - 30;
  const a = 0.36;
  const p = (r: number, t: number) => `${(CX + r * Math.sin(t)).toFixed(1)} ${(CY + r * Math.cos(t)).toFixed(1)}`;
  return `M${p(r1, -a)} A${r1} ${r1} 0 0 0 ${p(r1, a)} L${p(r2, a)} A${r2} ${r2} 0 0 1 ${p(r2, -a)} Z`;
}

/** The stage label's position. */
export const STAGE_LABEL = { x: CX, y: CY + R0 - 48 };

/** The drawing's bounds: from above the stage to past the back row's corners. */
export function viewBox(): { x: number; y: number; w: number; h: number } {
  const back = radius(17) + 12;
  const span = angle(SLOTS - 1) + SLOT_ANGLE;
  const halfW = back * Math.sin(span);
  const top = CY + R0 - 90;
  const bottom = CY + back;
  return { x: CX - halfW, y: top, w: 2 * halfW, h: bottom - top };
}
