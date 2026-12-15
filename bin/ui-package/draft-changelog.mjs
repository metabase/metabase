import { execFileSync } from "node:child_process";
import console from "node:console";
import { relative } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

import {
  APP_ALLOWLIST,
  APP_RELATIVE_ONLY_FILES,
  repoRoot,
} from "../../frontend/ui-package/scripts/app-allowlist.ts";

export const manifestPath = "frontend/ui-package/package.json";
export const stableVersion = /^(?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){2}$/;
export const commitId = /^[a-f0-9]{40}$/;

const paths = [
  "frontend/ui-package/src",
  manifestPath,
  "frontend/ui-package/README.md",
  "frontend/ui-package/vite.config.ts",
  "postcss.config.js",
  "frontend/build/shared/rspack/svgo-config.js",
  "frontend/ui-package/tsconfig.lib.json",
  "frontend/ui-package/scripts",
  "frontend/src/metabase/ui",
  "frontend/fonts/Lato",
  "LICENSE-AGPL.txt",
  ":(glob)patches/@mantine+*.patch",
  ...[...Object.values(APP_ALLOWLIST), ...APP_RELATIVE_ONLY_FILES].map((file) =>
    relative(repoRoot, file),
  ),
  ":(exclude,glob)**/*.spec.*",
  ":(exclude,glob)**/*.test.*",
  ":(exclude,glob)**/*.stories.*",
  ":(exclude,glob)**/__tests__/**",
];

/** @param {string[]} args */
export function git(...args) {
  return execFileSync("git", args, {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  });
}

/** @param {string} sha */
export function packageVersion(sha) {
  if (!commitId.test(sha)) {
    throw new Error("Expected a full source commit SHA.");
  }
  const manifest = JSON.parse(git("show", `${sha}:${manifestPath}`));
  if (
    typeof manifest?.version !== "string" ||
    !stableVersion.test(manifest.version)
  ) {
    throw new Error("Release preparation requires a stable package version.");
  }
  return manifest.version;
}

/** @param {string} source @param {string} bump */
export function releaseRange(source, bump) {
  const index = ["major", "minor", "patch"].indexOf(bump);
  if (index < 0) {
    throw new Error("Select a patch, minor or major bump.");
  }
  const version = packageVersion(source);
  const tag = `ui-v${version}`;
  let baseline;
  try {
    baseline = git("rev-parse", "--verify", `refs/tags/${tag}^{commit}`).trim();
    git("merge-base", "--is-ancestor", baseline, source);
  } catch {
    throw new Error(`Cannot verify ${tag} as an ancestor of ${source}.`);
  }
  if (packageVersion(baseline) !== version) {
    throw new Error(
      `${tag} does not match the package version at that commit.`,
    );
  }
  const target = version
    .split(".")
    .map((part, i) => (i < index ? part : i === index ? BigInt(part) + 1n : 0))
    .join(".");
  return { source, tag, baseline, version, target };
}

/** @param {string} source @param {string} bump */
export function releaseEvidence(source, bump) {
  const range = releaseRange(source, bump);
  const commits = git(
    "log",
    "--full-history",
    "--diff-merges=first-parent",
    "--format=%H",
    `${range.baseline}..${source}`,
    "--",
    ...paths,
  ).trim();
  const sources = [];
  for (const sha of commits ? commits.split("\n") : []) {
    const changed = git(
      "diff-tree",
      "--root",
      "-r",
      "--diff-merges=first-parent",
      "--no-commit-id",
      "--name-only",
      "--no-renames",
      "-z",
      sha,
      "--",
      ...paths,
    )
      .split("\0")
      .filter(Boolean);
    if (changed.length) {
      sources.push({ index: sources.length, sha, paths: changed });
    }
  }
  return { ...range, sources };
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  try {
    console.log(
      JSON.stringify(
        releaseEvidence(process.argv[2], process.argv[3]),
        null,
        2,
      ),
    );
  } catch (err) {
    console.error(
      err instanceof Error ? err.message : "Cannot read release evidence.",
    );
    process.exitCode = 1;
  }
}
