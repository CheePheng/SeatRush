// Prints the status and the response headers of one URL, the Content-Security-Policy split into its
// directives, and checks that the policy is there (ARCHITECTURE.md Section 11). For `wrangler dev` (M6)
// and, from M9, the deployed Worker:
//
//   node scripts/headers.mjs http://localhost:8787/
//
// Exit code 1 if the request fails or the answer has no Content-Security-Policy.

const url = process.argv[2];
if (!url) {
  console.error("Usage: node scripts/headers.mjs <URL>");
  process.exitCode = 2;
} else {
  main(url).catch((error) => {
    console.error(`headers: ${url}: ${error instanceof Error ? error.message : String(error)}`);
    process.exitCode = 1;
  });
}

async function main(target) {
  const response = await fetch(target, { redirect: "manual" });
  await response.arrayBuffer();
  console.log(`headers: GET ${target} -> ${response.status}`);
  for (const [name, value] of response.headers) console.log(`  ${name}: ${value}`);
  const csp = response.headers.get("content-security-policy");
  if (csp === null) {
    console.log("headers: no Content-Security-Policy");
    process.exitCode = 1;
    return;
  }
  console.log("headers: Content-Security-Policy directives:");
  for (const directive of csp.split(";").map((part) => part.trim()).filter(Boolean)) console.log(`  ${directive}`);
}
