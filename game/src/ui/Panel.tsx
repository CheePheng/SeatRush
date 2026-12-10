// "How it works": says plainly what runs where (the show in this page; the Java engine on GitHub, not
// live) and shows the engine's latest CI show, from game/src/ci-show.json, which scripts/ci-show.mjs
// writes from the run itself. A full-height sheet over the game, which keeps running; Close or Escape
// returns focus to where it was. Not a modal <dialog>: the rest of the page is made inert instead.

import { useEffect, useRef } from "preact/hooks";
import { COPY } from "../copy";
import { SETTINGS } from "../settings";
import ci from "../ci-show.json";

const REPO = "https://github.com/CheePheng/SeatRush";

interface Props {
  open: boolean;
  seed: number | null;
  onClose: () => void;
}

export function Panel({ open, seed, onClose }: Props) {
  const heading = useRef<HTMLHeadingElement>(null);

  useEffect(() => {
    if (!open) return;
    heading.current?.focus({ preventScroll: true });
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.preventDefault();
        onClose();
      }
    };
    document.addEventListener("keydown", onKey);
    return () => document.removeEventListener("keydown", onKey);
  }, [open]);

  if (!open) return null;
  const p = COPY.panel;
  const date = new Date(ci.playedAt);
  const played = date.toLocaleString("en-GB", { day: "numeric", month: "long", year: "numeric", hour: "2-digit", minute: "2-digit", timeZone: "UTC", timeZoneName: "short" });

  return (
    <div class="panel" role="dialog" aria-modal="true" aria-labelledby="panel-title">
      <div class="panel-head">
        <h2 id="panel-title" ref={heading} tabIndex={-1}>
          {p.title}
        </h2>
        <button type="button" class="text-button" onClick={onClose}>
          {p.close}
        </button>
      </div>
      <div class="panel-body">
        <h3>{p.hereTitle}</h3>
        <p>{p.here(SETTINGS.hall.rows * SETTINGS.hall.seatsPerRow, SETTINGS.bots.count, SETTINGS.queue.gateRatePerSec)}</p>

        <h3>{p.engineTitle}</h3>
        <p>{p.engine}</p>

        <h3>{p.ciTitle}</h3>
        <ul class="proof">
          <li>{p.ciNumbers(ci.sold, ci.seats, ci.durationWallMs / 1000, ci.fastForwarded)}</li>
          <li>{p.ciTwice(ci.secondTicketsRefused, ci.seatLedgerMismatches)}</li>
          <li>{p.ciCharged(ci.chargedTwice, ci.paymentsRetried)}</li>
        </ul>
        <p class="quiet">
          {p.ciWhen(played, ci.commit.slice(0, 7))}{" "}
          <a href={ci.runUrl} target="_blank" rel="noopener">
            {p.ciLink}
            <span class="sr-only"> {COPY.sr.newTab}</span>
          </a>
        </p>

        <h3>{p.promisesTitle}</h3>
        <dl class="promises">
          {p.promises.map(([title, how]) => (
            <div key={title}>
              <dt>{title}</dt>
              <dd>{how}</dd>
            </div>
          ))}
        </dl>

        <h3>{p.stagedTitle}</h3>
        {p.staged.map((line) => (
          <p key={line}>{line}</p>
        ))}
        {seed !== null && <p class="quiet">{p.seed(seed)}</p>}

        <h3>{p.codeTitle}</h3>
        <p>
          <a href={REPO} target="_blank" rel="noopener">
            {p.code}
            <span class="sr-only"> {COPY.sr.newTab}</span>
          </a>
        </p>
        <p class="footer-note">{p.footer}</p>
      </div>
    </div>
  );
}
