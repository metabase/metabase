import console from "node:console";
import { lstatSync, readFileSync, writeFileSync } from "node:fs";
import process from "node:process";
import { pathToFileURL } from "node:url";

import { git, manifestPath, releaseEvidence } from "./draft-changelog.mjs";

const changelogPath = "frontend/ui-package/CHANGELOG.md";
const header = "# Changelog\n\n";

/** @param {unknown} value @returns {value is Record<string, unknown>} */
function isRecord(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

/** @param {string} file @param {ReturnType<typeof releaseEvidence>} evidence @param {string} repo */
function readDraft(file, evidence, repo) {
  const invalid = () =>
    new Error(
      "Invalid changelog draft. Provide an explicit no-change outcome or plain-text bullets with sources from the release range.",
    );
  const contents = readFileSync(file, "utf8");
  if (!contents.trim() || contents.length > 16000) {
    throw invalid();
  }
  /** @type {unknown} */
  let draft;
  try {
    draft = JSON.parse(contents);
  } catch {
    throw invalid();
  }
  if (!isRecord(draft)) {
    throw invalid();
  }
  if (draft.outcome === "no-change" && Object.keys(draft).length === 1) {
    return null;
  }
  if (
    draft.outcome !== "release" ||
    !Array.isArray(draft.bullets) ||
    !draft.bullets.length ||
    Object.keys(draft).length !== 2
  ) {
    throw invalid();
  }
  return draft.bullets.map((bullet) => {
    if (
      !isRecord(bullet) ||
      Object.keys(bullet).length !== 2 ||
      typeof bullet.text !== "string" ||
      !/^[\p{L}\p{N}]/u.test(bullet.text) ||
      bullet.text.trim() !== bullet.text ||
      /[<>[\]`\\*_~&]|\p{C}|\p{Zl}|\p{Zp}|https?:|www\./iu.test(bullet.text) ||
      !Array.isArray(bullet.sources) ||
      !bullet.sources.length
    ) {
      throw invalid();
    }
    const links = [...new Set(bullet.sources)].map((index) => {
      const source = Number.isInteger(index)
        ? evidence.sources[index]
        : undefined;
      if (!source) {
        throw invalid();
      }
      const sha = source.sha;
      return `[${sha.slice(0, 7)}](https://github.com/${repo}/commit/${sha})`;
    });
    return `- ${bullet.text} (${links.join(", ")})`;
  });
}

/** @param {ReturnType<typeof releaseEvidence>} evidence @param {string[]} bullets @param {string} date */
function releaseFiles({ source, version, target }, bullets, date) {
  const oldManifest = git("show", `${source}:${manifestPath}`);
  const history = git("show", `${source}:${changelogPath}`);
  if (
    !history.startsWith(header) ||
    history.split("\n").some((line) => line.startsWith(`## ${target} `))
  ) {
    throw new Error("Cannot prepend a release to this changelog.");
  }
  const versionField = new RegExp(
    `("version"\\s*:\\s*")${version.replaceAll(".", "\\.")}"`,
  );
  const nextManifest = oldManifest.replace(
    versionField,
    (_match, prefix) => `${prefix}${target}"`,
  );
  if (
    JSON.stringify(JSON.parse(nextManifest)) !==
    JSON.stringify({ ...JSON.parse(oldManifest), version: target })
  ) {
    throw new Error("Cannot change only the package version.");
  }
  return {
    [manifestPath]: nextManifest,
    [changelogPath]: `${header}## ${target} (${date})\n\n${bullets.join("\n")}\n\n${history.slice(header.length)}`,
  };
}

/** @param {string} mode @param {string} source @param {string} bump @param {string} file @param {string} repo */
export function checkReleaseFiles(mode, source, bump, file, repo) {
  if (
    !/^[a-z0-9-]+\/[a-z0-9_.-]+$/.test(repo) ||
    !["apply", "verify"].includes(mode)
  ) {
    throw new Error(
      "Expected apply or verify and the fixed release repository.",
    );
  }
  const evidence = releaseEvidence(source, bump);
  const bullets = readDraft(file, evidence, repo);
  if (mode === "apply" && !bullets) {
    return "No consumer-facing changes";
  }
  if (!bullets) {
    throw new Error("No consumer-facing changes. Do not push a release.");
  }
  if (git("status", "--porcelain")) {
    throw new Error("Release preparation requires a clean worktree.");
  }
  if (mode === "apply") {
    if (git("rev-parse", "HEAD").trim() !== source) {
      throw new Error(
        "Release preparation requires a checkout of the pinned source commit.",
      );
    }
    const files = releaseFiles(
      evidence,
      bullets,
      new Date().toISOString().slice(0, 10),
    );
    for (const path of Object.keys(files)) {
      if (!lstatSync(path).isFile()) {
        throw new Error(`Expected a regular file: ${path}.`);
      }
    }
    for (const [path, contents] of Object.entries(files)) {
      writeFileSync(path, contents);
    }
  } else {
    if (
      git("rev-list", "--parents", "-n", "1", "HEAD")
        .trim()
        .split(" ")
        .slice(1)
        .join(" ") !== source ||
      git("diff", "--summary", source, "HEAD") ||
      git("diff", "--name-only", source, "HEAD").trim() !==
        `${changelogPath}\n${manifestPath}`
    ) {
      throw new Error(
        "Expected one commit on the pinned source changing only the manifest and changelog.",
      );
    }
    const date = new Date(
      Number(git("show", "-s", "--format=%ct", "HEAD")) * 1000,
    )
      .toISOString()
      .slice(0, 10);
    const files = releaseFiles(evidence, bullets, date);
    if (
      Object.entries(files).some(
        ([path, contents]) => git("show", `HEAD:${path}`) !== contents,
      )
    ) {
      throw new Error(
        "The committed files do not match the validated release entry and version.",
      );
    }
  }
  return evidence.target;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  try {
    console.log(checkReleaseFiles(...process.argv.slice(2)));
  } catch (err) {
    console.error(
      err instanceof Error ? err.message : "Cannot validate release files.",
    );
    process.exitCode = 1;
  }
}
