/**
 * Cypress uses repo-relative paths, while timings.json is relative to e2e/support.
 * Normalize both inputs before comparing them or combining different runs.
 * @param {unknown} data
 * @returns {Map<string, number>}
 */
function readTimings(data) {
  /** @type {Map<string, number>} */
  const timings = new Map();
  if (
    !data ||
    typeof data !== "object" ||
    !("durations" in data) ||
    !Array.isArray(data.durations)
  ) {
    return timings;
  }

  /** @type {unknown[]} */
  const rows = data.durations;
  for (const row of rows) {
    if (
      !row ||
      typeof row !== "object" ||
      !("spec" in row) ||
      typeof row.spec !== "string" ||
      !row.spec ||
      !("duration" in row) ||
      typeof row.duration !== "number" ||
      !Number.isFinite(row.duration) ||
      row.duration < 0
    ) {
      continue;
    }
    const spec = row.spec.replace(/^e2e\/test\//, "../test/");
    timings.set(spec, row.duration);
  }
  return timings;
}

/** @param {{oldTimings: unknown, newTimings: unknown}} options */
const extractChangedTimings = ({ oldTimings, newTimings }) => {
  const previous = readTimings(oldTimings);
  const durations = [];
  for (const [spec, duration] of readTimings(newTimings)) {
    if (previous.get(spec) !== duration) {
      durations.push({ spec, duration });
    }
  }
  return {
    changedTimings: { durations },
    hasChanges: durations.length > 0,
  };
};

module.exports = { extractChangedTimings, readTimings };
