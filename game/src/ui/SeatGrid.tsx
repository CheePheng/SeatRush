// The seats of one block, as a grid: rows from the front, arrow keys, Home and End to move, Enter or a
// tap to take one. Each seat is a 44 px target named like "Row F, seat 12, free".

import { useEffect, useRef, useState } from "preact/hooks";
import { numberOf, rowLetter, seatsOfBlock } from "../model/hall";
import type { Show } from "../model/show";
import { COPY } from "../copy";

interface Props {
  show: Show;
  block: number;
  label: string;
  onPick: (seat: number) => void;
}

export function SeatGrid({ show, block, label, onPick }: Props) {
  const hall = show.hall;
  const ids = seatsOfBlock(hall, block);
  const perRow = hall.perRow / 3;
  const [active, setActive] = useState(() => Math.max(0, ids.findIndex((id) => show.isFree(id))));
  const refs = useRef<(HTMLButtonElement | null)[]>([]);

  useEffect(() => {
    refs.current[active]?.focus({ preventScroll: true });
    // Only when the block opens: later moves focus themselves.
  }, [block]);

  const move = (to: number) => {
    const clamped = Math.max(0, Math.min(ids.length - 1, to));
    setActive(clamped);
    refs.current[clamped]?.focus({ preventScroll: true });
  };

  const onKey = (i: number, e: KeyboardEvent) => {
    const row = Math.floor(i / perRow);
    const col = i % perRow;
    const keys: Record<string, number> = {
      ArrowRight: col < perRow - 1 ? i + 1 : i,
      ArrowLeft: col > 0 ? i - 1 : i,
      ArrowDown: i + perRow < ids.length ? i + perRow : i,
      ArrowUp: i - perRow >= 0 ? i - perRow : i,
      Home: e.ctrlKey ? 0 : row * perRow,
      End: e.ctrlKey ? ids.length - 1 : row * perRow + perRow - 1,
    };
    if (e.key in keys) {
      e.preventDefault();
      move(keys[e.key]!);
    }
  };

  const rows = [];
  for (let r = 0; r < ids.length / perRow; r++) {
    const cells = [];
    for (let c = 0; c < perRow; c++) {
      const i = r * perRow + c;
      const id = ids[i]!;
      const yours = show.isYours(id);
      const free = show.isFree(id);
      const state = yours ? COPY.turn.yours : free ? COPY.turn.free : COPY.turn.taken;
      cells.push(
        <div role="gridcell" key={id}>
          <button
            ref={(el) => {
              refs.current[i] = el;
            }}
            type="button"
            class={`seat-button ${yours ? "yours" : free ? "free" : "taken"}`}
            tabIndex={i === active ? 0 : -1}
            aria-label={COPY.turn.seatName(rowLetter(hall, id), numberOf(hall, id), state.toLowerCase())}
            aria-disabled={!free}
            onClick={() => {
              setActive(i);
              onPick(id);
            }}
            onKeyDown={(e) => onKey(i, e as unknown as KeyboardEvent)}
          >
            <span class="seat-dot" aria-hidden="true" />
          </button>
        </div>,
      );
    }
    rows.push(
      <div role="row" key={r} class="seat-row">
        <span class="row-letter" aria-hidden="true">
          {rowLetter(hall, ids[r * perRow]!)}
        </span>
        {cells}
      </div>,
    );
  }

  return (
    <div class="seat-grid" role="grid" aria-label={label}>
      {rows}
    </div>
  );
}
