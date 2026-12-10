// The crowd: in the waiting room, one dot per buyer scattered about (yours vermilion); when the doors
// open they line up in queue order, and the line moves as the gate lets buyers through. One dot is one
// buyer. Hidden with reduced motion, where only the numbers are shown (Section 8).

import { useMemo } from "preact/hooks";
import { stream } from "../model/random";
import { type Show, VISITOR } from "../model/show";
import { COPY } from "../copy";

const COLS = 29;
const ROWS = 12;
const PITCH = 12;
const LEFT = 30;
const TOP = 8;
export const CROWD_CAPACITY = COLS * ROWS;
const W = LEFT + COLS * PITCH + 4;
const H = TOP + ROWS * PITCH + 4;

interface Props {
  show: Show;
}

export function Crowd({ show }: Props) {
  const room = show.settings.bots.waitingAtDoors;
  // Scattered places in the waiting room, fixed per show.
  const scattered = useMemo(() => {
    const random = stream(show.seed, 3);
    return Array.from({ length: room + 1 }, () => ({
      x: LEFT + 4 + random() * (COLS * PITCH - 8),
      y: TOP + 4 + random() * (ROWS * PITCH - 8),
    }));
  }, [show]);

  const dots = [];
  if (!show.doorsOpen) {
    for (let id = 0; id <= room; id++) {
      const p = scattered[id]!;
      dots.push(<Dot key={id} id={id} x={p.x} y={p.y} />);
    }
  } else {
    const end = Math.min(show.queue.length, show.head + CROWD_CAPACITY);
    for (let i = show.head; i < end; i++) {
      const id = show.queue[i]!;
      // A snake, like the lanes of a queue barrier: the first row runs from the gate, the next back, so
      // each step forward is to the next spot along and no dot jumps across the line.
      const k = i - show.head;
      const row = Math.floor(k / COLS);
      const col = row % 2 === 0 ? k % COLS : COLS - 1 - (k % COLS);
      const x = LEFT + col * PITCH + PITCH / 2;
      const y = TOP + row * PITCH + PITCH / 2;
      dots.push(<Dot key={id} id={id} x={x} y={y} />);
    }
  }

  return (
    <figure class="crowd" aria-hidden="true">
      <svg viewBox={`0 0 ${W} ${H}`} preserveAspectRatio="xMidYMid meet">
        {show.doorsOpen && (
          <g class="gate">
            <line x1={LEFT - 6} y1={TOP} x2={LEFT - 6} y2={TOP + PITCH * 2} />
            <text x={LEFT - 10} y={TOP + PITCH} text-anchor="end" dominant-baseline="middle">
              {COPY.queue.gate}
            </text>
          </g>
        )}
        {dots}
      </svg>
      <figcaption>{COPY.queue.dotKey}</figcaption>
    </figure>
  );
}

function Dot({ id, x, y }: { id: number; x: number; y: number }) {
  return (
    <circle
      class={id === VISITOR ? "dot you" : "dot"}
      r={id === VISITOR ? 4.6 : 3.6}
      style={{ transform: `translate(${x.toFixed(1)}px, ${y.toFixed(1)}px)` }}
    />
  );
}
