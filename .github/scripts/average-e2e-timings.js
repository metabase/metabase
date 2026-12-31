const { execFileSync } = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");

const { readTimings } = require("./extract-changed-timings");

/**
 * @typedef {{ owner: string, repo: string }} Repo
 * @typedef {{ id: number, created_at: string, expired: boolean }} Artifact
 * @typedef {{
 *   listArtifactsForRepo: (params: Repo & { name: string, per_page: number, page: number }) => Promise<{data: {artifacts: Artifact[]}}>,
 *   downloadArtifact: (params: Repo & { artifact_id: number, archive_format: "zip" }) => Promise<{data: ArrayBuffer | Buffer}>
 * }} Actions
 */

/**
 * @param {{github: {rest: {actions: Actions}}, context: {repo: Repo}, daysBack?: number, existingTimingsPath?: string}} options
 */
const collectAndAverageTimings = async ({
  github,
  context,
  daysBack = 7,
  existingTimingsPath = "e2e/support/timings.json",
}) => {
  const actions = github.rest.actions;
  const cutoffDate = new Date();
  cutoffDate.setUTCDate(cutoffDate.getUTCDate() - daysBack);
  const ids = await findMergedTimingArtifacts(
    actions,
    context.repo,
    cutoffDate,
  );
  if (!ids.size) {
    throw new Error("No timing artifacts found in the specified time range");
  }

  const directory = path.dirname(existingTimingsPath);
  // This job runs before dependencies are installed. Only accept paths from the
  // current checkout, including when an old artifact mentions a deleted spec.
  const specs = new Set(
    fs
      .readdirSync(path.resolve(directory, "../test/scenarios"), {
        recursive: true,
        encoding: "utf8",
      })
      .filter((file) => /\.cy\.spec\.[jt]sx?$/.test(file))
      .map((file) => "../test/scenarios/" + file.split(path.sep).join("/")),
  );
  const averages = createAverages();
  const tempDir = fs.mkdtempSync(path.join(directory, ".e2e-timings-"));
  let artifactCount = 0;
  try {
    for (const id of ids) {
      try {
        const { data } = await actions.downloadArtifact({
          ...context.repo,
          artifact_id: id,
          archive_format: "zip",
        });
        // All runs share the same artifact name. Read just the expected member
        // without leaving extracted files behind for the next run.
        const archive = path.join(tempDir, "timings.zip");
        fs.writeFileSync(archive, new Uint8Array(data));
        const text = execFileSync("unzip", ["-p", archive, "runTimings.json"], {
          encoding: "utf8",
          maxBuffer: 8 * 1024 * 1024,
        });
        const dataFromRun = readTimings(JSON.parse(text));
        if (averages.add(dataFromRun, specs)) {
          artifactCount++;
        }
      } catch (error) {
        console.warn(
          `Skipping timing artifact ${id}: ${error instanceof Error ? error.message : "unreadable artifact"}`,
        );
      }
    }
    if (!artifactCount) {
      throw new Error("No valid timing data extracted from artifacts");
    }

    const fresh = averages.values();
    const durations = reconcileTimings(existingTimingsPath, specs, fresh);
    const staged = path.join(tempDir, "timings.json");
    fs.writeFileSync(staged, JSON.stringify({ durations }, null, 2));
    fs.renameSync(staged, existingTimingsPath);
    console.log(
      `Used ${artifactCount}/${ids.size} artifacts: ${fresh.length} updated, ${durations.length - fresh.length} retained`,
    );
    return { artifactCount };
  } finally {
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
};

/**
 * @param {string} existingTimingsPath
 * @param {Set<string>} specs
 * @param {{spec: string, duration: number}[]} fresh
 */
function reconcileTimings(existingTimingsPath, specs, fresh) {
  // The producer uploads changes only. A missing observation means "keep
  // the previous estimate", not a zero or another sample for the mean.
  const merged = new Map(fresh.map((row) => [row.spec, row]));
  if (fs.existsSync(existingTimingsPath)) {
    const previous = readTimings(
      JSON.parse(fs.readFileSync(existingTimingsPath, "utf8")),
    );
    for (const [spec, duration] of previous) {
      if (specs.has(spec) && !merged.has(spec)) {
        merged.set(spec, { spec, duration });
      }
    }
  }
  return [...merged.values()].sort((a, b) => a.spec.localeCompare(b.spec));
}

/** @param {Actions} actions @param {Repo} repo @param {Date} cutoffDate */
async function findMergedTimingArtifacts(actions, repo, cutoffDate) {
  /** @type {Set<number>} */
  const ids = new Set();
  for (let page = 1; ; page++) {
    // A listing failure is not the end of the requested averaging window.
    const {
      data: { artifacts },
    } = await actions.listArtifactsForRepo({
      ...repo,
      name: "merged-e2e-timings",
      per_page: 100,
      page,
    });
    for (const artifact of artifacts) {
      if (!artifact.expired && new Date(artifact.created_at) > cutoffDate) {
        ids.add(artifact.id);
      }
    }
    if (
      artifacts.length < 100 ||
      artifacts.some((a) => new Date(a.created_at) <= cutoffDate)
    ) {
      return ids;
    }
  }
}

function createAverages() {
  /** @type {Map<string, {count: number, sum: number}>} */
  const totals = new Map();
  return {
    /** @param {Map<string,number>} rows @param {Set<string>} [specs] */
    add(rows, specs) {
      let used = false;
      for (const [spec, duration] of rows) {
        if (specs && !specs.has(spec)) {
          continue;
        }
        used = true;
        const total = totals.get(spec) ?? { sum: 0, count: 0 };
        total.count++;
        total.sum += duration;
        totals.set(spec, total);
      }
      return used;
    },
    values() {
      return Array.from(totals, ([spec, { sum, count }]) => ({
        spec,
        duration: Math.round(sum / count),
      }));
    },
  };
}

/** @param {unknown[]} timingDataArray */
const averageTimings = (timingDataArray) => {
  if (!timingDataArray.length) {
    throw new Error("No timing data to process");
  }
  const averages = createAverages();
  for (const data of timingDataArray) {
    averages.add(readTimings(data));
  }
  return { durations: averages.values() };
};

module.exports = { collectAndAverageTimings, averageTimings };
