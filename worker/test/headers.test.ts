// D27, Section 11: the static assets' _headers come from one template, and production can frame the game
// in the portfolio and nowhere else.

import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
// @ts-expect-error: a plain Node script, imported as it is
import { DEV_FRAME_ORIGIN, PORTFOLIO_ORIGIN, frameAncestors, makeHeaders } from "../../scripts/make-headers.mjs";

const SCRIPT = fileURLToPath(new URL("../../scripts/make-headers.mjs", import.meta.url));

/** The headers of one rule ("/*" or "/assets/*") of a _headers text. */
function rule(text: string, path: string): Map<string, string> {
  const headers = new Map<string, string>();
  let inside = false;
  for (const line of text.split("\n")) {
    if (line.trimStart().startsWith("#") || line.trim() === "") {
      if (line.trim() === "") inside = false;
      continue;
    }
    if (!line.startsWith(" ")) {
      inside = line.trim() === path;
      continue;
    }
    if (inside) {
      const colon = line.indexOf(":");
      headers.set(line.slice(0, colon).trim().toLowerCase(), line.slice(colon + 1).trim());
    }
  }
  return headers;
}

function directives(csp: string): Map<string, string> {
  return new Map(csp.split(";").map((part) => part.trim()).filter(Boolean).map((part) => {
    const space = part.indexOf(" ");
    return [part.slice(0, space), part.slice(space + 1)];
  }));
}

describe("the _headers template and its generator", () => {
  it("production frame-ancestors is exactly 'self' plus the portfolio origin", () => {
    expect(PORTFOLIO_ORIGIN).toBe("https://portfolio.doctorwilddoctorwild.workers.dev");
    const csp = rule(makeHeaders(), "/*").get("content-security-policy") ?? "";
    expect(directives(csp).get("frame-ancestors")).toBe("'self' https://portfolio.doctorwilddoctorwild.workers.dev");
    expect(frameAncestors()).toBe("'self' https://portfolio.doctorwilddoctorwild.workers.dev");
    expect(csp.match(/frame-ancestors/g)).toHaveLength(1);
  });

  it("only a dev build adds the local frame harness", () => {
    const csp = rule(makeHeaders({ dev: true }), "/*").get("content-security-policy") ?? "";
    expect(DEV_FRAME_ORIGIN).toBe("http://localhost:5174");
    expect(directives(csp).get("frame-ancestors"))
      .toBe("'self' https://portfolio.doctorwilddoctorwild.workers.dev http://localhost:5174");
    expect(makeHeaders()).not.toContain("localhost");
  });

  it("has Section 11's headers, and no X-Frame-Options or CORS header", () => {
    const text = makeHeaders();
    const all = rule(text, "/*");
    expect([...directives(all.get("content-security-policy") ?? "")]).toEqual([
      ["default-src", "'self'"], ["script-src", "'self'"], ["style-src", "'self'"], ["img-src", "'self' data:"],
      ["font-src", "'self'"], ["connect-src", "'self'"],
      ["frame-ancestors", "'self' https://portfolio.doctorwilddoctorwild.workers.dev"],
      ["base-uri", "'none'"], ["form-action", "'none'"], ["object-src", "'none'"],
    ]);
    expect(all.get("referrer-policy")).toBe("strict-origin-when-cross-origin");
    expect(all.get("x-content-type-options")).toBe("nosniff");
    expect(all.get("permissions-policy")).toBe("camera=(), microphone=(), geolocation=(), payment=()");
    expect([...all.keys()].sort()).toEqual(
      ["content-security-policy", "permissions-policy", "referrer-policy", "x-content-type-options"]);
    expect(rule(text, "/assets/*").get("cache-control")).toBe("public, max-age=31536000, immutable");
    expect(text.toLowerCase()).not.toContain("x-frame-options");
    expect(text.toLowerCase()).not.toContain("access-control");
  });

  it("refuses a template whose frame-ancestors it would not fill itself", () => {
    const template = readFileSync(fileURLToPath(new URL("../headers.template", import.meta.url)), "utf8");
    expect(() => makeHeaders({ template: template.replace("{{FRAME_ANCESTORS}}", "*") })).toThrow();
    expect(() => makeHeaders({ template: `${template}\n/x\n  Content-Security-Policy: frame-ancestors {{FRAME_ANCESTORS}}\n` }))
      .toThrow();
    expect(() => makeHeaders({ template: template.replace("frame-ancestors {{FRAME_ANCESTORS}}; ",
      "frame-ancestors {{FRAME_ANCESTORS}}; frame-ancestors *; ") })).toThrow();
  });

  it("the script writes what makeHeaders makes", () => {
    const dir = mkdtempSync(join(tmpdir(), "seat-rush-headers-"));
    try {
      execFileSync(process.execPath, [SCRIPT, "--out", join(dir, "_headers")]);
      expect(readFileSync(join(dir, "_headers"), "utf8")).toBe(makeHeaders());
      execFileSync(process.execPath, [SCRIPT, "--dev", "--out", join(dir, "dev", "_headers")]);
      expect(readFileSync(join(dir, "dev", "_headers"), "utf8")).toBe(makeHeaders({ dev: true }));
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
