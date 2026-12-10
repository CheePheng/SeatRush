// The crowd: in the waiting room, one dot per buyer scattered about (yours vermilion); when the doors
// open they line up in queue order, and the line moves as the gate lets buyers through. One dot is one
// buyer. Hidden with reduced motion, where only the numbers are shown (Section 8).
//
// The dots are drawn on a canvas by one animation loop that reads the show directly. They were SVG
// circles with a CSS transition each: about 350 transitions restarted ten times a second kept the main
// thread 58% busy at full speed and saturated it on a CPU slowed 4 times (play-tests, 2026-12-10).

import { useEffect, useMemo, useRef } from "preact/hooks";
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
const R = 3.6;
const R_YOU = 4.6;
/** How fast a dot closes on its place: most of the way in about 600 ms, easing out. */
const TAU_MS = 140;

interface Props {
  show: Show;
}

export function Crowd({ show }: Props) {
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const room = show.settings.bots.waitingAtDoors;
  // Scattered places in the waiting room, fixed per show.
  const scattered = useMemo(() => {
    const random = stream(show.seed, 3);
    return Array.from({ length: room + 1 }, () => ({
      x: LEFT + 4 + random() * (COLS * PITCH - 8),
      y: TOP + 4 + random() * (ROWS * PITCH - 8),
    }));
  }, [show]);

  useEffect(() => {
    const canvas = canvasRef.current;
    const ctx = canvas?.getContext("2d");
    if (!canvas || !ctx) return;
    const css = getComputedStyle(canvas);
    const ink = css.getPropertyValue("--ink").trim() || "#191714";
    const you = css.getPropertyValue("--you").trim() || "#f0451a";
    const buyers = show.settings.bots.count + 1;
    // Where each buyer's dot is drawn now; NaN until it is first shown.
    const px = new Float32Array(buyers).fill(Number.NaN);
    const py = new Float32Array(buyers).fill(Number.NaN);
    const shown: number[] = [];
    const tx: number[] = [];
    const ty: number[] = [];
    let raf = 0;
    let last = performance.now();
    let drawn = "";

    const targets = () => {
      shown.length = tx.length = ty.length = 0;
      if (!show.doorsOpen) {
        for (let id = 0; id <= room; id++) {
          shown.push(id);
          tx.push(scattered[id]!.x);
          ty.push(scattered[id]!.y);
        }
        return;
      }
      const end = Math.min(show.queue.length, show.head + CROWD_CAPACITY);
      for (let i = show.head; i < end; i++) {
        // A snake, like the lanes of a queue barrier: the first row runs from the gate, the next back,
        // so each step forward is to the next spot along and no dot jumps across the line.
        const k = i - show.head;
        const row = Math.floor(k / COLS);
        const col = row % 2 === 0 ? k % COLS : COLS - 1 - (k % COLS);
        shown.push(show.queue[i]!);
        tx.push(LEFT + col * PITCH + PITCH / 2);
        ty.push(TOP + row * PITCH + PITCH / 2);
      }
    };

    const frame = (now: number) => {
      raf = requestAnimationFrame(frame);
      const dt = Math.min(now - last, 100);
      last = now;
      const ease = 1 - Math.exp(-dt / TAU_MS);
      const dpr = window.devicePixelRatio || 1;
      const w = Math.round(canvas.clientWidth * dpr);
      const h = Math.round(canvas.clientHeight * dpr);
      if (w === 0 || h === 0) return;
      const resized = canvas.width !== w || canvas.height !== h;
      if (resized) {
        canvas.width = w;
        canvas.height = h;
      }
      targets();
      let moving = false;
      for (let j = 0; j < shown.length; j++) {
        const id = shown[j]!;
        if (Number.isNaN(px[id]!)) {
          px[id] = tx[j]!;
          py[id] = ty[j]!;
          moving = true;
          continue;
        }
        const dx = tx[j]! - px[id]!;
        const dy = ty[j]! - py[id]!;
        if (Math.abs(dx) > 0.02 || Math.abs(dy) > 0.02) {
          px[id] = px[id]! + dx * ease;
          py[id] = py[id]! + dy * ease;
          moving = true;
        } else {
          px[id] = tx[j]!;
          py[id] = ty[j]!;
        }
      }
      const key = `${show.doorsOpen}|${show.head}|${show.queue.length}`;
      if (!moving && !resized && key === drawn) return;
      drawn = key;
      const scale = w / W;
      ctx.setTransform(scale, 0, 0, scale, 0, 0);
      ctx.clearRect(0, 0, W, H);
      ctx.fillStyle = ink;
      ctx.beginPath();
      let yours = -1;
      for (const id of shown) {
        if (id === VISITOR) {
          yours = id;
          continue;
        }
        ctx.moveTo(px[id]! + R, py[id]!);
        ctx.arc(px[id]!, py[id]!, R, 0, Math.PI * 2);
      }
      ctx.fill();
      if (yours !== -1) {
        ctx.fillStyle = you;
        ctx.beginPath();
        ctx.arc(px[yours]!, py[yours]!, R_YOU, 0, Math.PI * 2);
        ctx.fill();
      }
    };
    raf = requestAnimationFrame(frame);
    return () => cancelAnimationFrame(raf);
  }, [show, scattered, room]);

  return (
    <figure class="crowd" aria-hidden="true">
      <div class="crowd-box">
        <svg viewBox={`0 0 ${W} ${H}`} preserveAspectRatio="xMidYMid meet">
          {show.doorsOpen && (
            <g class="gate">
              <line x1={LEFT - 6} y1={TOP} x2={LEFT - 6} y2={TOP + PITCH * 2} />
              <text x={LEFT - 10} y={TOP + PITCH} text-anchor="end" dominant-baseline="middle">
                {COPY.queue.gate}
              </text>
            </g>
          )}
        </svg>
        <canvas ref={canvasRef} />
      </div>
      <figcaption>{COPY.queue.dotKey}</figcaption>
    </figure>
  );
}
