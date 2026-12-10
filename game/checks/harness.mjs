// The cross-origin frame harness: a page on http://localhost:5174 that frames the game (served by
// `vite preview` on http://localhost:4173) the way the portfolio's viewer frames an outside site, with
// the same sandbox and allow attributes as the portfolio's site viewer. The page has a
// header above the frame and a tall footer below it, so it can scroll: if the game ever scrolled its
// parent page (a focus() without preventScroll), the checks would see it.
//
//   node checks/harness.mjs            serves it until stopped; open http://localhost:5174/?w=390&h=844

import { createServer } from "node:http";

export const HARNESS_PORT = 5174;
export const SANDBOX = "allow-scripts allow-same-origin allow-forms allow-popups allow-popups-to-escape-sandbox allow-downloads";
export const ALLOW = "fullscreen; autoplay; clipboard-write; microphone";
export const HEADER_PX = 48;

function page(url) {
  const w = Number(url.searchParams.get("w") ?? 390);
  const h = Number(url.searchParams.get("h") ?? 844);
  const src = url.searchParams.get("src") ?? "http://localhost:4173/";
  const esc = (s) => String(s).replace(/[&<>"]/g, (c) => `&#${c.charCodeAt(0)};`);
  return `<!doctype html>
<html lang="en"><head><meta charset="utf-8"><title>Frame harness</title>
<style>
  html, body { margin: 0; background: #fff; font: 14px system-ui, sans-serif; }
  header { height: ${HEADER_PX}px; box-sizing: border-box; padding: 14px 12px; background: #e9eaec; }
  iframe { display: block; width: ${w}px; height: ${h}px; border: 0; }
  footer { height: 1200px; background: #f4f4f5; }
</style></head>
<body>
<header>Frame harness: the game in a cross-origin frame, as the portfolio shows it</header>
<iframe src="${esc(src)}" title="Seat Rush" allow="${ALLOW}" sandbox="${SANDBOX}"></iframe>
<footer></footer>
</body></html>`;
}

export function startHarness(port = HARNESS_PORT) {
  const server = createServer((req, res) => {
    const url = new URL(req.url ?? "/", `http://localhost:${port}`);
    if (url.pathname === "/favicon.ico") {
      res.writeHead(204).end();
      return;
    }
    if (url.pathname !== "/") {
      res.writeHead(404).end();
      return;
    }
    res.writeHead(200, { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" }).end(page(url));
  });
  return new Promise((resolve) => server.listen(port, "localhost", () => resolve(server)));
}

if (import.meta.url === `file:///${process.argv[1]?.replace(/\\/g, "/")}`) {
  await startHarness();
  console.log(`harness: http://localhost:${HARNESS_PORT}/?w=390&h=844`);
}
