/* eslint-disable no-console */
import { readFileSync } from "fs";
import { dirname, resolve } from "path";
import { fileURLToPath } from "url";

const __dirname = dirname(fileURLToPath(import.meta.url));

// The repo root is left out: the app is on React 19, while the package and the
// scaffold stay on React 18 until 3.0. Plugins bundle their own React.
const files = new Map([
  ["custom-viz sdk", resolve(__dirname, "../package.json")],
  ["viz template", resolve(__dirname, "../src/templates/package.json")],
]);

const parsedFiles = new Map(
  [...files].map(([label, filePath]) => [
    label,
    JSON.parse(readFileSync(filePath, "utf-8")),
  ]),
);

const PACKAGES = new Set(["react", "@types/react"]);

function getVersion(
  pkg: Record<string, Record<string, string> | undefined>,
  name: string,
): string | undefined {
  for (const field of ["dependencies", "devDependencies", "peerDependencies"]) {
    const section = pkg[field];
    if (section?.[name]) {
      return section[name];
    }
  }
  return undefined;
}

let failed = false;

const normalize = (v: string) => v.replace(/^[\^~]/, "");

for (const packageName of PACKAGES) {
  const versions = [...parsedFiles].map(([label, pkg]) => ({
    label,
    version: getVersion(pkg, packageName),
  }));

  const declared = versions.filter((v) => v.version !== undefined);
  const unique = new Set(declared.map((v) => normalize(v.version!)));
  const status = unique.size > 1 ? "MISMATCH" : "ok";

  console.log(`\n${packageName} [${status}]`);
  for (const { label, version } of versions) {
    console.log(`  ${label}: ${version ?? "(not declared)"}`);
  }

  if (unique.size > 1) {
    failed = true;
  }
}

if (failed) {
  console.error(
    "\nVersion mismatch detected. Please align package versions across the files above.",
  );
  process.exit(1);
}

console.log("\nAll package versions are consistent.");
