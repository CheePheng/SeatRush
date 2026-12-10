// Ninefold Hall, as the engine's Hall.java defines it: rows A (front) to R of 24 seats, seat ids from 1
// row by row, nine blocks (rows and seats in thirds), and a rank for every seat, 1 for the best.

export interface Hall {
  rows: number;
  perRow: number;
  count: number;
  /** Rank by seat id (index 0 unused): front and centre first. */
  rank: Int32Array;
  /** Seat ids, best first. */
  bestFirst: number[];
}

const DEPTHS = ["Front", "Middle", "Back"] as const;
const SIDES = ["left", "centre", "right"] as const;

export function makeHall(rows: number, perRow: number): Hall {
  const count = rows * perRow;
  const ids = Array.from({ length: count }, (_, i) => i + 1);
  const row = (id: number) => Math.floor((id - 1) / perRow);
  const number = (id: number) => ((id - 1) % perRow) + 1;
  // Twice the distance from the front centre: a row back counts the same as a seat further out.
  const distance = (id: number) => 2 * row(id) + Math.abs(2 * number(id) - (perRow + 1));
  ids.sort((a, b) => distance(a) - distance(b) || row(a) - row(b) || number(a) - number(b));
  const rank = new Int32Array(count + 1);
  ids.forEach((id, i) => (rank[id] = i + 1));
  return { rows, perRow, count, rank, bestFirst: ids };
}

export function rowOf(hall: Hall, id: number): number {
  return Math.floor((id - 1) / hall.perRow);
}

export function numberOf(hall: Hall, id: number): number {
  return ((id - 1) % hall.perRow) + 1;
}

export function rowLetter(hall: Hall, id: number): string {
  return String.fromCharCode(65 + rowOf(hall, id));
}

/** Such as "F12". */
export function label(hall: Hall, id: number): string {
  return rowLetter(hall, id) + numberOf(hall, id);
}

/** 0 to 8: depth (front, middle, back) times 3 plus side (left, centre, right). */
export function blockOf(hall: Hall, id: number): number {
  const depth = Math.floor((rowOf(hall, id) * 3) / hall.rows);
  const side = Math.floor(((numberOf(hall, id) - 1) * 3) / hall.perRow);
  return depth * 3 + side;
}

export function blockName(block: number): string {
  return `${DEPTHS[Math.floor(block / 3)]} ${SIDES[block % 3]}`;
}

/** The seat ids of a block, row by row from the front. */
export function seatsOfBlock(hall: Hall, block: number): number[] {
  const rowsPer = hall.rows / 3;
  const seatsPer = hall.perRow / 3;
  const firstRow = Math.floor(block / 3) * rowsPer;
  const firstSeat = (block % 3) * seatsPer + 1;
  const ids: number[] = [];
  for (let r = firstRow; r < firstRow + rowsPer; r++) {
    for (let s = firstSeat; s < firstSeat + seatsPer; s++) ids.push(r * hall.perRow + s);
  }
  return ids;
}
