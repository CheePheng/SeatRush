// Tests for scripts/ci-report.mjs: node --test "scripts/tests/*.test.mjs". Each case writes small
// reports in the formats of Surefire, Failsafe, Vitest and node --test (and a Maven log) to a
// temporary folder and runs the script on them, as CI does. Set CI_REPORT_SCRIPT to the path of
// another copy of the script to run the same cases against it.

import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const script = process.env.CI_REPORT_SCRIPT ?? fileURLToPath(new URL("../ci-report.mjs", import.meta.url));

/** Writes the files (relative path -> content) to a new folder and runs the script there. */
function run(files, ...args) {
  const dir = mkdtempSync(join(tmpdir(), "ci-report-"));
  try {
    for (const [path, content] of Object.entries(files)) {
      mkdirSync(dirname(join(dir, path)), { recursive: true });
      writeFileSync(join(dir, path), content);
    }
    const result = spawnSync(process.execPath, [script, ...args], { cwd: dir, encoding: "utf8" });
    const lines = (result.stdout + result.stderr).split(/\r?\n/).filter(Boolean);
    return {
      code: result.status,
      lines,
      notices: lines.filter((l) => l.startsWith("::notice ")),
      errors: lines.filter((l) => l.startsWith("::error ")),
    };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

const java = { "java.runtime.version": "25.0.1+8-LTS", "java.vendor": "Eclipse Adoptium", "os.name": "Linux", "os.arch": "amd64" };

/** A report as Surefire and Failsafe write them: properties, then test cases. */
function surefire(name, cases, properties = {}) {
  const props = Object.entries({ ...java, ...properties })
    .map(([k, v]) => `    <property name="${k}" value="${v}"/>`).join("\n");
  return `<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="${name}" tests="${cases.length}" errors="0" skipped="0" failures="0">
  <properties>
${props}
  </properties>
${cases.map((c) => c.replaceAll("CLASS", name)).join("\n")}
</testsuite>
`;
}

const passed = (test, output) => `  <testcase name="${test}" classname="CLASS" time="0.1"${output === undefined ? "/>"
  : `>\n    <system-out><![CDATA[${output}]]></system-out>\n  </testcase>`}`;
const skipped = (test) => `  <testcase name="${test}" classname="CLASS" time="0"><skipped message="off"/></testcase>`;
const failed = (test, message) => `  <testcase name="${test}" classname="CLASS" time="0.2">
    <failure message="${message}" type="org.opentest4j.AssertionFailedError"><![CDATA[stack trace]]></failure>
  </testcase>`;

const testcontainers = { "seatrush.test.db": "testcontainers" };
const summary = `<?xml version="1.0" encoding="UTF-8"?>
<failsafe-summary result="null" timeout="false"><completed>1</completed><errors>0</errors></failsafe-summary>
`;
const mavenLog = `[INFO] --- surefire:3.5.4:test (default-test) @ engine ---
[INFO] Downloading from central: https://repo.maven.apache.org/maven2/org/junit/platform/junit-platform-launcher/6.0.1/junit-platform-launcher-6.0.1.pom
[INFO] Downloaded from central: https://repo.maven.apache.org/maven2/org/junit/platform/junit-platform-launcher/6.0.1/junit-platform-launcher-6.0.1.pom (3.0 kB at 81 kB/s)
09:41:02.123 [main] INFO tc.testcontainers/ryuk:0.14.0 -- Container testcontainers/ryuk:0.14.0 started in PT0.5S
09:41:04.456 [main] INFO tc.postgres:18 -- Container postgres:18 started in PT1.9S
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 1
[INFO] --- failsafe:3.5.4:integration-test (default) @ engine ---
[INFO] Downloading from central: https://repo.maven.apache.org/maven2/org/apache/maven/surefire/surefire-api/3.5.4/surefire-api-3.5.4.jar
2026-12-09T09:42:01.789Z  INFO 4242 --- [main] tc.postgres:18 : Container postgres:18 started in PT1.1S
`;

const engineFiles = {
  "surefire-reports/TEST-dev.seatrush.engine.EngineApplicationTests.xml": surefire("dev.seatrush.engine.EngineApplicationTests", [
    passed("contextLoads"),
    passed("runsOnPostgreSql18", "SELECT version() = PostgreSQL 18.1 (Debian 18.1-1.pgdg13+2) on x86_64-pc-linux-gnu, 64-bit\n"),
  ], testcontainers),
  "surefire-reports/TEST-dev.seatrush.engine.seats.SeatServiceTests.xml": surefire("dev.seatrush.engine.seats.SeatServiceTests", [
    skipped("notToday"),
  ], testcontainers),
  "failsafe-reports/TEST-dev.seatrush.engine.PackagedJarIT.xml": surefire("dev.seatrush.engine.PackagedJarIT", [
    passed("startsTheJar", "packaged jar: Start-Class dev.seatrush.engine.EngineApplication\npackaged jar: health UP\n"),
  ], testcontainers),
  "failsafe-reports/failsafe-summary.xml": summary,
  "maven.log": mavenLog,
};
const engineArgs = ["--database", "testcontainers", "--require", "dev.seatrush.engine.PackagedJarIT",
  "--show", "SELECT version() = ", "--show", "packaged jar: health", "--maven-log", "maven.log",
  "Engine tests=surefire-reports", "Engine integration tests=failsafe-reports"];

test("an engine run that passes every check prints its facts as notices and exits 0", () => {
  const result = run(engineFiles, ...engineArgs);
  assert.equal(result.code, 0, result.lines.join("\n"));
  assert.deepEqual(result.errors, []);
  assert.deepEqual(result.notices, [
    "::notice title=Engine tests::3 tests, 0 failures, 0 errors, 1 skipped, in 2 report files; seatrush.test.db=testcontainers; " +
      "SELECT version() = PostgreSQL 18.1 (Debian 18.1-1.pgdg13+2) on x86_64-pc-linux-gnu, 64-bit; " +
      "Java 25.0.1+8-LTS (Eclipse Adoptium), Linux amd64",
    "::notice title=Engine integration tests::1 test, 0 failures, 0 errors, 0 skipped, in 2 report files; " +
      "seatrush.test.db=testcontainers; packaged jar: health UP; Java 25.0.1+8-LTS (Eclipse Adoptium), Linux amd64",
    "::notice title=dev.seatrush.engine.PackagedJarIT::ran 1 test, all passed (Engine integration tests)",
    "::notice title=Maven downloads::2 \"Downloading from\" lines, every one naming central (https://repo.maven.apache.org/maven2/)",
    "::notice title=Testcontainers::surefire:test (default-test) started testcontainers/ryuk:0.14.0 once, postgres:18 once; " +
      "failsafe:integration-test (default) started postgres:18 once",
  ]);
});

test("failed and broken tests fail the run, each named with its message", () => {
  const result = run({
    "r/TEST-a.B.xml": surefire("a.B", [
      passed("fine"),
      failed("wrongCount", "expected: &lt;0&gt; but was: &lt;1&gt;"),
      `  <testcase name="crashes" classname="a.B"><error type="java.lang.IllegalStateException"><![CDATA[java.lang.IllegalStateException: no seat & no hold
\tat a.B.crashes(B.java:12)]]></error></testcase>`,
    ]),
  }, "Run=r");
  assert.equal(result.code, 1);
  assert.equal(result.notices[0], "::notice title=Run::3 tests, 1 failure, 1 error, 0 skipped, in 1 report file; " +
    "Java 25.0.1+8-LTS (Eclipse Adoptium), Linux amd64");
  assert.deepEqual(result.errors, [
    "::error title=Run%3A a.B wrongCount::failure: expected: <0> but was: <1>",
    // Without a message attribute, the first lines of the trace, taken from CDATA as written.
    "::error title=Run%3A a.B crashes::error: java.lang.IllegalStateException: no seat & no hold%0A\tat a.B.crashes(B.java:12)",
  ]);
});

test("only the first six failed tests are named, the rest counted, so the step's error annotations suffice", () => {
  const cases = Array.from({ length: 9 }, (_, i) => failed(`t${i}`, `boom ${i}`));
  const result = run({ "r/TEST-x.Y.xml": surefire("x.Y", cases) }, "Run=r");
  assert.equal(result.code, 1);
  assert.equal(result.errors.length, 7);
  assert.equal(result.errors[5], "::error title=Run%3A x.Y t5::failure: boom 5");
  assert.equal(result.errors[6], "::error title=Run::3 more failed tests not shown here");
});

test("a required class that did not run, or whose test was skipped, fails the run", () => {
  const absent = run({ "r/TEST-a.B.xml": surefire("a.B", [passed("fine")]) }, "--require", "a.PackagedJarIT", "Run=r");
  assert.equal(absent.code, 1);
  assert.deepEqual(absent.errors, ["::error title=a.PackagedJarIT::did not run"]);

  const skippedOnly = run({ "r/TEST-a.PackagedJarIT.xml": surefire("a.PackagedJarIT", [skipped("startsTheJar")]) },
    "--require", "a.PackagedJarIT", "Run=r");
  assert.equal(skippedOnly.code, 1);
  assert.deepEqual(skippedOnly.errors, ["::error title=a.PackagedJarIT::1 test, 0 passed"]);
});

test("a run on another database than the one required, or none recorded, fails", () => {
  const zonky = run({ "r/TEST-a.B.xml": surefire("a.B", [passed("fine")], { "seatrush.test.db": "zonky" }) },
    "--database", "testcontainers", "Run=r");
  assert.equal(zonky.code, 1);
  assert.match(zonky.notices[0], /seatrush\.test\.db=zonky/);
  assert.deepEqual(zonky.errors, ["::error title=Run::seatrush.test.db=zonky, expected testcontainers"]);

  const unrecorded = run({ "r/TEST-a.B.xml": surefire("a.B", [passed("fine")]) }, "--database", "testcontainers", "Run=r");
  assert.equal(unrecorded.code, 1);
  assert.deepEqual(unrecorded.errors, ["::error title=Database::no report records seatrush.test.db"]);
});

test("a download from another repository, or from elsewhere under central's name, fails the run", () => {
  const files = { "r/TEST-a.B.xml": surefire("a.B", [passed("fine")]) };
  const other = run({
    ...files,
    "maven.log": `${mavenLog}[INFO] Downloading from flyway-community-db-support: https://maven.pkg.github.com/flyway/x.pom\n`,
  }, "--maven-log", "maven.log", "Run=r");
  assert.equal(other.code, 1);
  assert.deepEqual(other.errors, [
    "::error title=Maven downloads::1 of 3 \"Downloading from\" lines name another repository: flyway-community-db-support (1)",
    "::error title=Maven downloads::1 of 3 downloads are not from https://repo.maven.apache.org/maven2/, " +
      "the first: https://maven.pkg.github.com/flyway/x.pom",
  ]);
  assert.ok(!other.notices.some((n) => n.startsWith("::notice title=Maven downloads")));

  const disguised = run({
    ...files,
    "maven.log": "[INFO] Downloading from central: https://repo.example.test/maven2/x.pom\n",
  }, "--maven-log", "maven.log", "Run=r");
  assert.equal(disguised.code, 1);
  assert.deepEqual(disguised.errors, ["::error title=Maven downloads::1 of 1 downloads are not from " +
    "https://repo.maven.apache.org/maven2/, the first: https://repo.example.test/maven2/x.pom"]);
});

test("a log without downloads or containers says so, and passes", () => {
  const result = run({ "r/TEST-a.B.xml": surefire("a.B", [passed("fine")]), "maven.log": "[INFO] BUILD SUCCESS\n" },
    "--maven-log", "maven.log", "Run=r");
  assert.equal(result.code, 0);
  assert.deepEqual(result.notices.slice(1), [
    "::notice title=Maven downloads::no \"Downloading from\" lines",
    "::notice title=Testcontainers::the log shows no container started",
  ]);
});

// _remote.repositories as Maven 3.10.2's resolver writes it (seen here on 2026-12-09).
const record = (...lines) => `#NOTE: This is a Maven Resolver internal implementation file, its format can be changed without prior notice.
#Wed Dec 09 17:57:56 GMT+08:00 2026
${lines.join("\n")}
`;
const fingerprint = "8fac3ebd6edbaca3c794783fa38088af0aa128e7";

test("a local repository whose every file came from central passes, however the log shows it", () => {
  const result = run({
    "r/TEST-a.B.xml": surefire("a.B", [passed("fine")]),
    "m2/com/ethlo/time/itu/1.10.2/_remote.repositories": record(`itu-1.10.2.jar>central-${fingerprint}=`,
      `itu-1.10.2.pom>central-${fingerprint}=`),
    "m2/org/x/y/1.0/_remote.repositories": record("y-1.0.pom>central="),
    "m2/org/x/y/1.0/y-1.0.pom": "<project/>",
  }, "--maven-repo", "m2", "Run=r");
  assert.equal(result.code, 0, result.lines.join("\n"));
  assert.equal(result.notices[1], "::notice title=Maven repository::3 files in 2 folders, every one recorded as downloaded from central");
});

test("a file from another repository, or installed by a local build, fails the run", () => {
  const result = run({
    "r/TEST-a.B.xml": surefire("a.B", [passed("fine")]),
    "m2/org/x/y/1.0/_remote.repositories": record(`y-1.0.pom>central-${fingerprint}=`, `y-1.0.jar>jitpack-${fingerprint}=`),
    "m2/org/x/z/1.0/_remote.repositories": record("z-1.0.jar>="),
  }, "--maven-repo", "m2", "Run=r");
  assert.equal(result.code, 1);
  assert.deepEqual(result.errors, ["::error title=Maven repository::2 of 3 files in m2 came from another repository: " +
    "jitpack (1), none (installed locally) (1)"]);

  const missing = run({ "r/TEST-a.B.xml": surefire("a.B", [passed("fine")]) }, "--maven-repo", "nowhere", "Run=r");
  assert.equal(missing.code, 1);
  assert.deepEqual(missing.errors, ["::error title=Maven repository::cannot read nowhere"]);
});

test("missing reports, a run with no test and an unreadable Maven log fail the run", () => {
  const result = run({ "failsafe-reports/failsafe-summary.xml": summary }, "--maven-log", "nowhere.log",
    "Gone=surefire-reports", "Empty=failsafe-reports");
  assert.equal(result.code, 1);
  assert.deepEqual(result.errors, [
    "::error title=Gone::no reports at surefire-reports",
    "::error title=Empty::no test ran (1 report file)",
    "::error title=Maven log::cannot read nowhere.log",
  ]);
});

test("Vitest's and node --test's reports count like Surefire's, and text inside output or comments is no test", () => {
  const vitest = `<?xml version="1.0" encoding="UTF-8" ?>
<testsuites name="vitest tests" tests="3" failures="0" errors="0" time="1.2">
    <testsuite name="worker/test/a.test.ts" tests="3" failures="0" errors="0" skipped="1" time="0.5">
        <testcase classname="worker/test/a.test.ts" name="routes &gt; refuses a foreign Origin" time="0.01">
        </testcase>
        <testcase classname="worker/test/a.test.ts" name="prints XML" time="0.01">
            <system-out><![CDATA[<testcase name="not a test"></testcase>]]></system-out>
        </testcase>
        <testcase classname="worker/test/a.test.ts" name="later" time="0">
            <skipped/>
        </testcase>
        <system-out><![CDATA[suite output: <testcase name="not a test either"/>]]></system-out>
    </testsuite>
</testsuites>
`;
  const node = `<?xml version="1.0" encoding="utf-8"?>
<testsuites>
	<testcase name="finds &amp;quot;::1&amp;quot;" time="0.04" classname="test" file="scripts/tests/check-log.test.mjs"/>
	<testcase name="todo" time="0" classname="test" file="scripts/tests/play.test.mjs">
		<skipped type="skipped" message="later"/>
	</testcase>
	<!-- <testcase name="commented out"/> -->
	<!-- tests 2 -->
	<!-- pass 1 -->
</testsuites>
`;
  const result = run({ "vitest.xml": vitest, "node-tests.xml": node }, "Worker tests=vitest.xml", "Script tests=node-tests.xml");
  assert.equal(result.code, 0, result.lines.join("\n"));
  assert.deepEqual(result.notices, [
    "::notice title=Worker tests::3 tests, 0 failures, 0 errors, 1 skipped, in 1 report file",
    "::notice title=Script tests::2 tests, 0 failures, 0 errors, 1 skipped, in 1 report file",
  ]);
});

test("titles and messages are escaped as GitHub's toolkit escapes them", () => {
  const result = run({ "r/TEST-a.B.xml": surefire("a.B", [failed("pays 100%, twice", "line one&#10;line two")]) },
    "Tests: engine, on Linux=r");
  assert.equal(result.code, 1);
  assert.equal(result.notices[0].split("::")[1], "notice title=Tests%3A engine%2C on Linux");
  assert.deepEqual(result.errors, ["::error title=Tests%3A engine%2C on Linux%3A a.B pays 100%25%2C twice::failure: line one%0Aline two"]);
});

test("usage errors exit with 2", () => {
  for (const args of [[], ["--require"], ["--colour", "red", "Run=r"], ["no-label"], ["=r"], ["Run="]]) {
    const result = run({}, ...args);
    assert.equal(result.code, 2, `${JSON.stringify(args)}: ${result.lines.join("\n")}`);
    assert.match(result.lines[0], /^ci-report: /);
  }
});
