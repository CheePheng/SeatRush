// The hall drawing. On the first screen it is the poster (every seat a ring); from your turn it is the
// live seat map: a free seat is an ink ring, a taken one a solid ink dot, yours vermilion. On the map
// only the nine blocks are targets: one tab stop, arrow keys between blocks, Enter to open one.

import { useMemo, useRef, useState } from "preact/hooks";
import { blockName, makeHall } from "../model/hall";
import { SETTINGS } from "../settings";
import type { Show } from "../model/show";
import { blockPath, seatPoints, STAGE_LABEL, stagePath, viewBox } from "./geometry";
import { COPY } from "../copy";

interface Props {
  show: Show | null;
  /** The poster has no states and no targets. */
  poster?: boolean;
  suggested?: number;
  onBlock?: (block: number) => void;
  /** Show time now, for the pulses of bots trying your seat. */
  now?: number;
  reducedMotion?: boolean;
  label?: string;
  className?: string;
  /** Crop to the front rows (the first screen on a short phone). */
  band?: boolean;
}

const POSTER_HALL = makeHall(SETTINGS.hall.rows, SETTINGS.hall.seatsPerRow);

export function HallMap({ show, poster, suggested = 0, onBlock, now = 0, reducedMotion, label, className, band }: Props) {
  const hall = show?.hall ?? POSTER_HALL;
  const points = useMemo(() => seatPoints(hall), [hall]);
  const vb = viewBox();
  const [focusBlock, setFocusBlock] = useState(-1);
  const [activeBlock, setActiveBlock] = useState(1);
  const blockRefs = useRef<(SVGPathElement | null)[]>([]);

  const seats = [];
  for (let id = 1; id < points.length; id++) {
    const p = points[id]!;
    let cls = "seat";
    if (!poster && show) {
      if (show.isYours(id)) cls += " yours";
      else if (!show.isFree(id)) cls += " taken";
    }
    seats.push(<circle key={id} class={cls} cx={p.x.toFixed(1)} cy={p.y.toFixed(1)} r={p.r.toFixed(2)} />);
  }

  const yours = show && show.visitor.seat > 0 && show.isYours(show.visitor.seat) ? show.visitor.seat : 0;
  const pulses =
    !reducedMotion && yours && show
      ? show.visitor.botTries.filter((t) => now - t < 1200).map((t) => {
          const p = points[yours]!;
          return <circle key={t} class="pulse" cx={p.x} cy={p.y} r={p.r * 1.2} />;
        })
      : null;

  const ring = suggested > 0 && !yours ? points[suggested] : undefined;

  const moveBlock = (to: number) => {
    setActiveBlock(to);
    blockRefs.current[to]?.focus({ preventScroll: true });
  };
  const onKey = (block: number) => (e: KeyboardEvent) => {
    const row = Math.floor(block / 3);
    const col = block % 3;
    let to = -1;
    if (e.key === "ArrowRight") to = row * 3 + Math.min(2, col + 1);
    else if (e.key === "ArrowLeft") to = row * 3 + Math.max(0, col - 1);
    else if (e.key === "ArrowDown") to = Math.min(2, row + 1) * 3 + col;
    else if (e.key === "ArrowUp") to = Math.max(0, row - 1) * 3 + col;
    else if (e.key === "Home") to = 0;
    else if (e.key === "End") to = 8;
    else if (e.key === "Enter" || e.key === " ") {
      e.preventDefault();
      onBlock?.(block);
      return;
    }
    if (to >= 0) {
      e.preventDefault();
      moveBlock(to);
    }
  };

  const height = band ? vb.h * 0.42 : vb.h;

  return (
    <svg
      class={`hall ${className ?? ""}`}
      viewBox={`${vb.x.toFixed(0)} ${vb.y.toFixed(0)} ${vb.w.toFixed(0)} ${height.toFixed(0)}`}
      preserveAspectRatio={band ? "xMidYMin slice" : "xMidYMid meet"}
      role={onBlock ? "group" : "img"}
      aria-label={label}
    >
      <path class="stage" d={stagePath()} />
      <text class="stage-label" x={STAGE_LABEL.x} y={STAGE_LABEL.y} text-anchor="middle" dominant-baseline="middle" aria-hidden="true">
        {COPY.turn.stage}
      </text>
      <g aria-hidden="true">{seats}</g>
      {ring && <circle class="suggested" cx={ring.x} cy={ring.y} r={ring.r + 7} aria-hidden="true" />}
      {pulses && <g aria-hidden="true">{pulses}</g>}
      {onBlock && show && (
        <g>
          {Array.from({ length: 9 }, (_, b) => (
            <path
              key={b}
              ref={(el) => {
                blockRefs.current[b] = el;
              }}
              class="block-hit"
              d={blockPath(b)}
              role="button"
              // SVG attributes keep their case, so the attribute is spelled out in lower case.
              tabindex={b === activeBlock ? 0 : -1}
              aria-label={COPY.turn.block(blockName(b), show.freeInBlock(b))}
              onClick={() => onBlock(b)}
              onKeyDown={onKey(b) as never}
              onFocus={() => {
                setFocusBlock(b);
                setActiveBlock(b);
              }}
              onBlur={() => setFocusBlock(-1)}
            />
          ))}
          {focusBlock >= 0 && (
            <g class="block-focus" aria-hidden="true">
              <path class="gap" d={blockPath(focusBlock, 6)} />
              <path class="ring" d={blockPath(focusBlock, 6)} />
            </g>
          )}
        </g>
      )}
    </svg>
  );
}
