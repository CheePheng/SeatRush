#!/usr/bin/env node
// After a deploy, keeps the two newest engine images in the account's registry and deletes the others (M9;
// ARCHITECTURE.md Section 13). Run by the deploy workflow, with CLOUDFLARE_API_TOKEN and CLOUDFLARE_ACCOUNT_ID
// set. wrangler lists and deletes the images; their ages come from the registry, since wrangler 4.171.0 tags each
// build with a random id (createBuildId): a tag's manifest names its image config, whose `created` is the build's
// time. The image the container app runs is never deleted, nor one whose time could not be read.
//
//   node scripts/cleanup-images.mjs [--dry-run]

import { execFileSync } from "node:child_process";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";

export const REPOSITORY = "seat-rush-engine";
export const KEEP = 2;
const REGISTRY = "registry.cloudflare.com";
const MANIFESTS = "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json, "
  + "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json";

/**
 * The tags to delete: every one but the `keep` newest by build time, never `inUse`, and never one whose time is
 * unknown (NaN). Ties go by tag, so every run chooses alike.
 */
export function imagesToDelete(images, inUse, keep = KEEP) {
  const timed = images.filter((image) => Number.isFinite(image.createdMs))
    .sort((a, b) => b.createdMs - a.createdMs || a.tag.localeCompare(b.tag));
  return timed.slice(keep).map((image) => image.tag).filter((tag) => tag !== inUse);
}

/** The JSON a wrangler command printed, from its first line that starts with `[` or `{`. */
export function jsonFrom(output) {
  const lines = output.split("\n");
  const start = lines.findIndex((line) => /^[[{]/.test(line.trim()));
  if (start < 0) throw new Error(`no JSON in wrangler's output: ${output.slice(0, 300)}`);
  return JSON.parse(lines.slice(start).join("\n"));
}

/**
 * The password in what `wrangler containers registries credentials --json` printed. Its error never quotes the
 * output, which may hold the password, since the workflow's log and annotations are public.
 */
export function passwordFrom(output) {
  let password;
  try {
    password = jsonFrom(output).password;
  } catch {
    password = undefined;
  }
  if (typeof password !== "string" || password === "") throw new Error("wrangler printed no registry credentials");
  return password;
}

/** The tag of this repository's image that an app of `wrangler containers list --json` runs, or null. */
export function tagInUse(apps) {
  for (const app of apps) {
    const image = String(app?.image ?? "");
    const at = image.lastIndexOf(`/${REPOSITORY}:`);
    if (at >= 0) return image.slice(at + REPOSITORY.length + 2);
  }
  return null;
}

export function wrangler(args) {
  return execFileSync("npx", ["--no-install", "wrangler", ...args], {
    encoding: "utf8",
    env: { ...process.env, WRANGLER_SEND_METRICS: "false" },
    stdio: ["ignore", "pipe", "pipe"],
  });
}

async function createdMs(accountId, tag, auth) {
  const base = `https://${REGISTRY}/v2/${accountId}/${REPOSITORY}`;
  const get = async (path, accept) => {
    const response = await fetch(`${base}/${path}`, { headers: { Authorization: auth, Accept: accept },
      signal: AbortSignal.timeout(20_000) });
    if (!response.ok) throw new Error(`${path}: ${response.status}`);
    return response.json();
  };
  let manifest = await get(`manifests/${tag}`, MANIFESTS);
  if (Array.isArray(manifest.manifests)) {
    const entry = manifest.manifests.find((m) => m.platform?.os === "linux" && m.platform?.architecture === "amd64")
      ?? manifest.manifests[0];
    manifest = await get(`manifests/${entry.digest}`, MANIFESTS);
  }
  const config = await get(`blobs/${manifest.config.digest}`, "application/json, */*");
  return Date.parse(config.created);
}

async function main() {
  const dryRun = process.argv.includes("--dry-run");
  const accountId = process.env.CLOUDFLARE_ACCOUNT_ID;
  if (!accountId) throw new Error("CLOUDFLARE_ACCOUNT_ID is not set");
  const tags = jsonFrom(wrangler(["containers", "images", "list", "--json"]))
    .find((entry) => entry.name === REPOSITORY)?.tags ?? [];
  const inUse = tagInUse(jsonFrom(wrangler(["containers", "list", "--json"])));
  const password = passwordFrom(wrangler(["containers", "registries", "credentials", "--pull",
    "--expiration-minutes", "5", "--json"]));
  if (process.env.GITHUB_ACTIONS === "true") console.log(`::add-mask::${password}`);
  const auth = `Basic ${Buffer.from(`v1:${password}`).toString("base64")}`;
  const images = [];
  for (const tag of tags) {
    images.push({ tag, createdMs: await createdMs(accountId, tag, auth).catch((error) => {
      console.log(`cleanup-images: ${REPOSITORY}:${tag}: no build time (${error.message}), kept`);
      return Number.NaN;
    }) });
  }
  const doomed = imagesToDelete(images, inUse);
  for (const tag of doomed) if (!dryRun) wrangler(["containers", "images", "delete", `${REPOSITORY}:${tag}`, "--skip-confirmation"]);
  const listed = images.map(({ tag, createdMs: ms }) => `${tag} (${Number.isFinite(ms) ? new Date(ms).toISOString() : "?"})`);
  console.log(`cleanup-images: ${images.length} ${REPOSITORY} images: ${listed.join(", ") || "none"}; the app runs ` +
    `${inUse ?? "(none found)"}; ${dryRun ? "would delete" : "deleted"} ${doomed.length}: ${doomed.join(", ") || "none"}`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => {
    console.error(`cleanup-images: ${error instanceof Error ? error.message : String(error)}`);
    process.exitCode = 1;
  });
}
