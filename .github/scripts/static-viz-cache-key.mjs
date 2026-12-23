#!/usr/bin/env node
// Zero-dependency cache-key calculator for static-viz bundles (EE and OSS).
// Runs on plain Node (including ubuntu-slim and backend jobs without bun install).

import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, readFileSync, statSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import { computeCljsCacheSpec, normalizeOs } from "./cljs-cache-key.mjs";

const CACHE_SCHEMA_VERSION = "v1";
const STATIC_VIZ_PATHS = [
  "resources/frontend_client/app/dist",
  ".github/static-viz-sources.yaml",
];

// Test and story files are never imported by rspack.static-viz.config.js.
// Static-viz builds verify the generated manifest against this filter.
const NON_PROD_FE_PATTERN =
  /(\.(unit|cy|tz|leak)\.spec\.|\.stories\.|\/__mocks__\/|\/__support__\/|\/test\/|\/tests\/)/;

export function isStaticVizInputFile(relPath) {
  if (
    relPath === "rspack.static-viz.config.js" ||
    relPath === "package.json" ||
    relPath === "bun.lock" ||
    relPath === ".nvmrc" ||
    relPath.startsWith("patches/") ||
    relPath.startsWith("frontend/build/shared/")
  ) {
    return true;
  }
  if (
    (relPath.startsWith("frontend/src/") ||
      relPath.startsWith("enterprise/frontend/src/")) &&
    !NON_PROD_FE_PATTERN.test(relPath)
  ) {
    return true;
  }
  return false;
}

function listStaticVizInputFiles(repoRoot) {
  const tracked = execFileSync(
    "git",
    [
      "ls-files",
      "--",
      "rspack.static-viz.config.js",
      "package.json",
      "bun.lock",
      ".nvmrc",
      "patches",
      "frontend/build/shared",
      "frontend/src",
      "enterprise/frontend/src",
    ],
    { cwd: repoRoot, encoding: "utf8", maxBuffer: 64 * 1024 * 1024 },
  )
    .split("\n")
    .map((line) => line.trim())
    .filter(Boolean);

  const files = tracked.filter(isStaticVizInputFile).sort();
  if (files.length === 0) {
    throw new Error("static-viz-cache-key: no input files matched");
  }
  return files;
}

function computeStaticVizCacheSpec(repoRoot, env = process.env) {
  const os = normalizeOs(env.RUNNER_OS);
  const cljsSpec = computeCljsCacheSpec(repoRoot, env);
  const files = listStaticVizInputFiles(repoRoot);

  const baseHash = createHash("sha256");
  baseHash.update(`schema:${CACHE_SCHEMA_VERSION}\0`);
  baseHash.update(`cljs:${cljsSpec.digest}\0`);
  for (const relPath of files) {
    const absPath = resolve(repoRoot, relPath);
    if (!existsSync(absPath) || !statSync(absPath).isFile()) {
      throw new Error(`static-viz-cache-key: missing file ${relPath}`);
    }
    baseHash.update(relPath);
    baseHash.update("\0");
    baseHash.update(readFileSync(absPath));
    baseHash.update("\0");
  }
  const baseDigest = baseHash.digest("hex");

  const makeEdition = (edition) => {
    const digest = createHash("sha256")
      .update(`edition:${edition}\0`)
      .update(baseDigest)
      .digest("hex");
    const prefix = `static-viz-${edition}-${os}-${CACHE_SCHEMA_VERSION}-`;
    return {
      edition,
      prefix,
      key: `${prefix}${digest}`,
      digest,
    };
  };

  return {
    paths: STATIC_VIZ_PATHS,
    cljs: cljsSpec,
    files,
    ee: makeEdition("ee"),
    oss: makeEdition("oss"),
  };
}

// Parse the simple `static_viz:` YAML list written by rspack.static-viz.config.js,
// including js-yaml folded scalar lines (`- >-` followed by indented path chunks).
export function parseStaticVizManifest(yamlText) {
  const lines = yamlText.split(/\r?\n/);
  const entries = [];
  let inList = false;

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (/^static_viz\s*:/.test(line)) {
      inList = true;
      continue;
    }
    if (!inList) continue;
    if (/^\S/.test(line) && line.trim() !== "") break;

    const itemMatch = line.match(/^\s*-\s+(.*)$/);
    if (!itemMatch) continue;
    const raw = itemMatch[1].trim();
    if (raw === ">-" || raw === ">") {
      const parts = [];
      while (i + 1 < lines.length && /^\s{4,}\S/.test(lines[i + 1])) {
        i++;
        parts.push(lines[i].trim());
      }
      if (parts.length > 0) entries.push(parts.join(" "));
    } else if (raw.length > 0) {
      entries.push(raw.replace(/^['"]|['"]$/g, ""));
    }
  }
  return entries;
}

export function verifyStaticVizManifest(repoRoot, manifestPath) {
  const absManifest = resolve(repoRoot, manifestPath);
  if (!existsSync(absManifest)) {
    throw new Error(
      `static-viz-cache-key: manifest does not exist: ${manifestPath}`,
    );
  }
  const manifestFiles = parseStaticVizManifest(
    readFileSync(absManifest, "utf8"),
  );
  if (manifestFiles.length === 0) {
    throw new Error(
      `static-viz-cache-key: manifest contains no static_viz entries: ${manifestPath}`,
    );
  }

  const covered = new Set(listStaticVizInputFiles(repoRoot));
  const missing = [];
  let checked = 0;
  for (const entry of manifestFiles) {
    // Generated CLJS outputs live under target/cljs_release and are covered by cljsSpec.
    if (entry.startsWith("target/") || entry.startsWith("/")) continue;
    checked++;
    if (!covered.has(entry)) {
      missing.push(entry);
    }
  }
  return { checked, missing };
}

function formatMultiline(name, lines) {
  return `${name}<<CACHE_KEYS_EOF\n${lines.join("\n")}\nCACHE_KEYS_EOF\n`;
}

function main(argv) {
  const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
  let verifyManifestPath = null;
  let editionFilter = null;
  let queryKey = null;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--verify-manifest") {
      verifyManifestPath = argv[++i];
      if (!verifyManifestPath) {
        throw new Error(
          "static-viz-cache-key: --verify-manifest requires a file path",
        );
      }
    } else if (arg === "--edition") {
      editionFilter = argv[++i];
      if (editionFilter !== "ee" && editionFilter !== "oss") {
        throw new Error(
          `static-viz-cache-key: invalid --edition '${editionFilter}'`,
        );
      }
    } else if (!arg.startsWith("-")) {
      queryKey = arg;
    } else {
      throw new Error(`static-viz-cache-key: unknown argument ${arg}`);
    }
  }

  if (verifyManifestPath) {
    const { checked, missing } = verifyStaticVizManifest(
      repoRoot,
      verifyManifestPath,
    );
    if (missing.length > 0) {
      process.stderr.write(
        `::error::static-viz-cache-key: ${missing.length} file(s) from ${verifyManifestPath} are missing from the cache key:\n`,
      );
      for (const f of missing) process.stderr.write(`  ${f}\n`);
      process.exit(1);
    }
    process.stdout.write(
      `Verified static-viz cache key covers all ${checked} manifest repo files.\n`,
    );
    return;
  }

  const spec = computeStaticVizCacheSpec(repoRoot);
  const singleValues = {
    "static-viz-ee-key": spec.ee.key,
    "static-viz-ee-prefix": spec.ee.prefix,
    "static-viz-oss-key": spec.oss.key,
    "static-viz-oss-prefix": spec.oss.prefix,
    "cljs-release-path": spec.cljs.path,
    "cljs-release-key": spec.cljs.key,
    "cljs-release-prefix": spec.cljs.prefix,
  };
  if (editionFilter) {
    const ed = spec[editionFilter];
    singleValues["static-viz-key"] = ed.key;
    singleValues["static-viz-prefix"] = ed.prefix;
  }

  if (queryKey) {
    if (queryKey === "static-viz-path") {
      process.stdout.write(`${spec.paths.join("\n")}\n`);
      return;
    }
    if (!(queryKey in singleValues)) {
      process.stderr.write(
        `::error::static-viz-cache-key: unknown output '${queryKey}'\n`,
      );
      process.exit(1);
    }
    process.stdout.write(`${singleValues[queryKey]}\n`);
    return;
  }

  process.stdout.write(formatMultiline("static-viz-path", spec.paths));
  for (const [k, v] of Object.entries(singleValues)) {
    process.stdout.write(`${k}=${v}\n`);
  }
}

if (
  process.argv[1] &&
  resolve(process.argv[1]) === fileURLToPath(import.meta.url)
) {
  try {
    main(process.argv.slice(2));
  } catch (err) {
    process.stderr.write(
      `::error::${err instanceof Error ? err.message : String(err)}\n`,
    );
    process.exit(1);
  }
}
