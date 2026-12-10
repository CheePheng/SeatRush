import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { defineConfig, type Plugin } from "vite";

const here = (path: string) => fileURLToPath(new URL(path, import.meta.url));

/** The local cross-origin frame harness (checks/harness.mjs), allowed to frame the preview only. */
const HARNESS_ORIGIN = "http://localhost:5174";

/**
 * `vite preview` serves dist/ with the headers of dist/_headers (written from worker/headers.template
 * by scripts/make-headers.mjs), as the live static host will, so the checks see the real CSP. The
 * harness's origin is added to frame-ancestors here, in the preview only; dist/_headers is unchanged.
 */
function previewHeaders(): Plugin {
  return {
    name: "seat-rush-preview-headers",
    configurePreviewServer(server) {
      const text = readFileSync(here("./dist/_headers"), "utf8");
      const rules: { pattern: RegExp; headers: [string, string][] }[] = [];
      for (const line of text.split(/\r?\n/)) {
        if (line.trim() === "" || line.trimStart().startsWith("#")) continue;
        if (!/^\s/.test(line)) {
          const glob = line.trim().replace(/[.+?^${}()|[\]\\]/g, "\\$&").replace(/\*/g, ".*");
          rules.push({ pattern: new RegExp(`^${glob}$`), headers: [] });
        } else {
          const colon = line.indexOf(":");
          rules.at(-1)!.headers.push([line.slice(0, colon).trim(), line.slice(colon + 1).trim()]);
        }
      }
      server.middlewares.use((req, res, next) => {
        const path = (req.url ?? "/").split("?")[0]!;
        for (const rule of rules) {
          if (!rule.pattern.test(path)) continue;
          for (const [name, value] of rule.headers) {
            res.setHeader(name, name === "Content-Security-Policy" ? value.replace("frame-ancestors ", `frame-ancestors ${HARNESS_ORIGIN} `) : value);
          }
        }
        next();
      });
    },
  };
}

export default defineConfig({
  base: "./",
  plugins: [previewHeaders()],
  oxc: { jsx: { runtime: "automatic", importSource: "preact" } },
  server: { fs: { allow: [here("."), here("../shared")] } },
  build: {
    target: "es2022",
    assetsInlineLimit: 0,
    modulePreload: { polyfill: false },
  },
});
