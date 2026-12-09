#!/usr/bin/env node
// Reads test reports (JUnit XML, as Surefire, Failsafe, Vitest and node --test write them) and,
// if given, a Maven log, and prints what CI must show as GitHub Actions annotations: each run's test
// counts, the database the engine's tests recorded, the test classes that had to run, where Maven
// downloaded from, and the containers Testcontainers started (ARCHITECTURE.md Section 13,
// "Workflows"). GitHub serves annotations through its public API without signing in; it does not
// serve job logs that way.
//
//   node scripts/ci-report.mjs [options] <label>=<report file or folder> ...
//
// A folder's *.xml files are read; files without test cases (Failsafe's summary) add nothing.
// Options, each repeatable where it makes sense:
//
//   --database <kind>   every report that records seatrush.test.db must record this kind, and at
//                       least one report must record it
//   --require <class>   a test class that must have run, with every one of its tests passed
//   --show <text>       adds to a run's notice the first line of its tests' output containing text
//   --maven-log <file>  counts Maven's "Downloading from" lines, each of which must name central and
//                       a Maven Central address, and lists the containers Testcontainers started
//                       under each plugin run
//   --maven-repo <dir>  reads Maven's local repository: the repository each file in it came from, as
//                       Maven's _remote.repositories files record it, must be central. This holds
//                       whether or not the log shows the downloads.
//
// Exit code 1 if a test failed, a run has no test or a check above fails; each such problem is
// also printed as an error annotation, as are the first failed tests. Exit code 2 for a usage
// error. Tested by scripts/tests/ci-report.test.mjs: node --test "scripts/tests/*.test.mjs".

import { readFileSync, readdirSync, statSync } from "node:fs";
import { basename, join } from "node:path";

const MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2/";
const DATABASE_PROPERTY = "seatrush.test.db";
// GitHub keeps 10 error annotations per step; the rest of the failed tests are counted in one.
const FAILED_TESTS_SHOWN = 6;

class UsageError extends Error {}

try {
  report(parseArguments(process.argv.slice(2)));
} catch (error) {
  if (!(error instanceof UsageError)) throw error;
  console.error(`ci-report: ${error.message}`);
  console.error("Usage: node scripts/ci-report.mjs [--database <kind>] [--require <class>] [--show <text>] " +
    "[--maven-log <file>] [--maven-repo <dir>] <label>=<report file or folder> ...");
  process.exitCode = 2;
}

function parseArguments(args) {
  const options = { runs: [], database: undefined, required: [], shown: [], mavenLog: undefined, mavenRepo: undefined };
  for (let i = 0; i < args.length; i++) {
    const arg = args[i];
    if (arg.startsWith("--")) {
      const value = args[++i];
      if (value === undefined || value === "") throw new UsageError(`${arg} needs a value`);
      if (arg === "--database") options.database = value;
      else if (arg === "--require") options.required.push(value);
      else if (arg === "--show") options.shown.push(value);
      else if (arg === "--maven-log") options.mavenLog = value;
      else if (arg === "--maven-repo") options.mavenRepo = value;
      else throw new UsageError(`unknown option ${arg}`);
    } else {
      const equals = arg.indexOf("=");
      if (equals <= 0 || equals === arg.length - 1) throw new UsageError(`expected <label>=<path>, got "${arg}"`);
      options.runs.push({ label: arg.slice(0, equals), path: arg.slice(equals + 1) });
    }
  }
  if (options.runs.length === 0) throw new UsageError("no reports given");
  return options;
}

function report(options) {
  const problems = [];
  const runs = options.runs.map((run) => ({ ...run, ...readRun(run.path) }));

  for (const run of runs) {
    if (run.missing) {
      problems.push([run.label, `no reports at ${run.path}`]);
      continue;
    }
    const failed = run.cases.filter((c) => c.outcome === "failure" || c.outcome === "error");
    const parts = [
      `${plural(run.cases.length, "test")}, ${plural(count(run.cases, "failure"), "failure")}, ` +
        `${plural(count(run.cases, "error"), "error")}, ${count(run.cases, "skipped")} skipped, ` +
        `in ${plural(run.files, "report file")}`,
    ];
    if (run.databases.size > 0) parts.push(`${DATABASE_PROPERTY}=${[...run.databases].join(", ")}`);
    for (const text of options.shown) {
      const line = run.output.find((l) => l.includes(text));
      if (line) parts.push(line.trim());
    }
    const java = run.properties;
    if (java["java.runtime.version"]) {
      parts.push(`Java ${java["java.runtime.version"]} (${java["java.vendor"] ?? "unknown vendor"}), ` +
        `${java["os.name"] ?? "unknown OS"} ${java["os.arch"] ?? ""}`.trim());
    }
    notice(run.label, parts.join("; "));
    if (run.cases.length === 0) problems.push([run.label, `no test ran (${plural(run.files, "report file")})`]);
    for (const c of failed.slice(0, FAILED_TESTS_SHOWN)) {
      problems.push([`${run.label}: ${c.classname} ${c.name}`.trim(), `${c.outcome}: ${c.message}`]);
    }
    if (failed.length > FAILED_TESTS_SHOWN) {
      problems.push([run.label, `${plural(failed.length - FAILED_TESTS_SHOWN, "more failed test")} not shown here`]);
    }
  }

  if (options.database !== undefined) {
    const recorded = runs.filter((run) => !run.missing && run.databases.size > 0);
    if (recorded.length === 0) problems.push(["Database", `no report records ${DATABASE_PROPERTY}`]);
    for (const run of recorded) {
      const others = [...run.databases].filter((kind) => kind !== options.database);
      if (others.length > 0) {
        problems.push([run.label, `${DATABASE_PROPERTY}=${others.join(", ")}, expected ${options.database}`]);
      }
    }
  }

  for (const name of options.required) {
    const cases = runs.flatMap((run) => (run.missing ? [] : run.cases.map((c) => ({ ...c, label: run.label }))))
      .filter((c) => c.classname === name);
    const passed = count(cases, "passed");
    if (cases.length === 0) {
      problems.push([name, "did not run"]);
    } else if (passed !== cases.length) {
      problems.push([name, `${plural(cases.length, "test")}, ${passed} passed`]);
    } else {
      notice(name, `ran ${plural(cases.length, "test")}, all passed (${[...new Set(cases.map((c) => c.label))].join(", ")})`);
    }
  }

  if (options.mavenLog !== undefined) {
    let log;
    try {
      log = readFileSync(options.mavenLog, "utf8");
    } catch {
      problems.push(["Maven log", `cannot read ${options.mavenLog}`]);
    }
    if (log !== undefined) reportMavenLog(log, problems);
  }

  if (options.mavenRepo !== undefined) reportMavenRepository(options.mavenRepo, problems);

  for (const [title, message] of problems) annotate("error", title, message);
  if (problems.length > 0) process.exitCode = 1;
}

/**
 * Maven's resolver writes a _remote.repositories file next to the files it downloads, one line per
 * file: "<file>><repository>=". The repository is the id, followed in Maven 3.10.2 by a dash and a
 * 40-digit fingerprint ("central-8fac3e...="); a file installed by a local build has none.
 */
function reportMavenRepository(dir, problems) {
  let records;
  try {
    records = readdirSync(dir, { recursive: true }).filter((path) => basename(path) === "_remote.repositories");
  } catch {
    problems.push(["Maven repository", `cannot read ${dir}`]);
    return;
  }
  const sources = new Map();
  let files = 0;
  for (const record of records) {
    for (const line of readFileSync(join(dir, record), "utf8").split(/\r?\n/)) {
      const entry = line.match(/^([^#][^>]*)>([^=]*)=/);
      if (!entry) continue;
      files++;
      const id = entry[2].replace(/-[0-9a-f]{40}$/, "") || "none (installed locally)";
      sources.set(id, (sources.get(id) ?? 0) + 1);
    }
  }
  const others = [...sources].filter(([id]) => id !== "central");
  if (others.length > 0) {
    problems.push(["Maven repository", `${others.reduce((n, [, k]) => n + k, 0)} of ${plural(files, "file")} in ${dir} ` +
      `came from another repository: ${others.map(([id, k]) => `${id} (${k})`).join(", ")}`]);
  } else {
    notice("Maven repository", files === 0
      ? `no downloaded file recorded in ${dir}`
      : `${plural(files, "file")} in ${plural(records.length, "folder")}, every one recorded as downloaded from central`);
  }
}

function reportMavenLog(log, problems) {
  let execution = "before any plugin";
  let downloads = 0;
  const repositories = new Map();
  const outsideCentral = [];
  const started = new Map();
  for (const line of log.split(/\r?\n/)) {
    // [INFO] --- surefire:3.5.4:test (default-test) @ engine ---
    const header = line.match(/--- ([\w.-]+):[\w.-]+:([\w.-]+) \(([^)]*)\) @ [\w.-]+ ---/);
    if (header) {
      execution = `${header[1]}:${header[2]} (${header[3]})`;
      continue;
    }
    // [INFO] Downloading from central: https://repo.maven.apache.org/maven2/...
    const download = line.match(/\bDownloading from ([^\s:]+): (\S+)/);
    if (download) {
      downloads++;
      repositories.set(download[1], (repositories.get(download[1]) ?? 0) + 1);
      if (!download[2].startsWith(MAVEN_CENTRAL)) outsideCentral.push(download[2]);
      continue;
    }
    // Testcontainers: "Container postgres:18 started in PT1.2S"
    const container = line.match(/\bContainer (\S+) started in /);
    if (container) {
      const images = started.get(execution) ?? new Map();
      images.set(container[1], (images.get(container[1]) ?? 0) + 1);
      started.set(execution, images);
    }
  }

  const others = [...repositories].filter(([id]) => id !== "central");
  if (others.length > 0) {
    problems.push(["Maven downloads", `${others.reduce((n, [, k]) => n + k, 0)} of ${downloads} "Downloading from" ` +
      `lines name another repository: ${others.map(([id, k]) => `${id} (${k})`).join(", ")}`]);
  }
  if (outsideCentral.length > 0) {
    problems.push(["Maven downloads", `${outsideCentral.length} of ${downloads} downloads are not from ${MAVEN_CENTRAL}, ` +
      `the first: ${outsideCentral[0]}`]);
  }
  if (others.length === 0 && outsideCentral.length === 0) {
    notice("Maven downloads", downloads === 0
      ? `no "Downloading from" lines`
      : `${downloads} "Downloading from" lines, every one naming central (${MAVEN_CENTRAL})`);
  }
  notice("Testcontainers", started.size === 0
    ? "the log shows no container started"
    : [...started].map(([run, images]) =>
      `${run} started ${[...images].map(([image, k]) => `${image} ${k === 1 ? "once" : `${k} times`}`).join(", ")}`)
      .join("; "));
}

/** The test cases, properties and test output of the JUnit XML reports at a path. */
function readRun(path) {
  let files;
  try {
    files = statSync(path).isDirectory()
      ? readdirSync(path).filter((name) => name.endsWith(".xml")).sort().map((name) => join(path, name))
      : [path];
  } catch {
    return { missing: true };
  }
  const run = { files: files.length, cases: [], properties: {}, databases: new Set(), output: [] };
  for (const file of files) {
    const parsed = parseReport(readFileSync(file, "utf8"));
    run.cases.push(...parsed.cases);
    run.output.push(...parsed.output);
    for (const [name, value] of Object.entries(parsed.properties)) {
      if (name === DATABASE_PROPERTY) run.databases.add(value);
      run.properties[name] ??= value;
    }
  }
  return run;
}

/**
 * One JUnit XML report. CDATA sections (test output, stack traces) are set aside first, so that
 * nothing written inside them can pass for an element, and put back as they are, after the text
 * around them is unescaped.
 */
function parseReport(xml) {
  const texts = [];
  const structure = xml
    .replace(/<!\[CDATA\[([\s\S]*?)\]\]>/g, (_, text) => `\u0000${texts.push(text) - 1}\u0000`)
    .replace(/<!--[\s\S]*?-->/g, "");
  const text = (s) => unescapeXml(s).replace(/\u0000(\d+)\u0000/g, (_, i) => texts[Number(i)]);

  const cases = [];
  for (const match of structure.matchAll(/<testcase\b([^>]*?)(?:\/>|>([\s\S]*?)<\/testcase>)/g)) {
    const attributes = match[1];
    const body = match[2] ?? "";
    const outcome = /<error\b/.test(body) ? "error" : /<failure\b/.test(body) ? "failure"
      : /<skipped\b/.test(body) ? "skipped" : "passed";
    let message = "";
    if (outcome === "error" || outcome === "failure") {
      const element = body.match(new RegExp(`<${outcome}\\b([^>]*?)(?:/>|>([\\s\\S]*?)</${outcome}>)`));
      message = attribute(element?.[1] ?? "", "message") ||
        text(element?.[2] ?? "").trim().split(/\r?\n/).slice(0, 5).join("\n");
    }
    cases.push({
      classname: attribute(attributes, "classname"),
      name: attribute(attributes, "name"),
      outcome,
      message: message.length > 1000 ? `${message.slice(0, 1000)}...` : message,
    });
  }

  const properties = {};
  for (const match of structure.matchAll(/<property\s+name="([^"]*)"\s+value="([^"]*)"\s*\/>/g)) {
    properties[unescapeXml(match[1])] ??= unescapeXml(match[2]);
  }

  const output = [];
  for (const match of structure.matchAll(/<system-out>([\s\S]*?)<\/system-out>/g)) {
    output.push(...text(match[1]).split(/\r?\n/).filter((line) => line.trim() !== ""));
  }
  return { cases, properties, output };
}

function attribute(attributes, name) {
  const match = attributes.match(new RegExp(`\\s${name}="([^"]*)"`));
  return match ? unescapeXml(match[1]) : "";
}

function unescapeXml(s) {
  return s.replace(/&(lt|gt|quot|apos|amp|#(\d+)|#x([0-9a-fA-F]+));/g, (entity, name, decimal, hex) => {
    if (decimal) return String.fromCodePoint(Number(decimal));
    if (hex) return String.fromCodePoint(parseInt(hex, 16));
    return { lt: "<", gt: ">", quot: '"', apos: "'", amp: "&" }[name] ?? entity;
  });
}

function plural(n, word) {
  return `${n} ${word}${n === 1 ? "" : "s"}`;
}

function count(cases, outcome) {
  return cases.filter((c) => c.outcome === outcome).length;
}

function notice(title, message) {
  annotate("notice", title, message);
}

/** A workflow command, escaped as GitHub's own toolkit escapes them. */
function annotate(kind, title, message) {
  const data = (s) => s.replace(/%/g, "%25").replace(/\r/g, "%0D").replace(/\n/g, "%0A");
  const property = (s) => data(s).replace(/:/g, "%3A").replace(/,/g, "%2C");
  console.log(`::${kind} title=${property(title)}::${data(message)}`);
}
