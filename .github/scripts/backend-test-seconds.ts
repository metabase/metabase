// Writes the time that each backend test namespace takes, from the JUnit reports of runs that passed.
// A job that runs as copies of one JVM (run-backend-test-copies.sh) divides its tests by these times.
//
//   bun .github/scripts/backend-test-seconds.ts <reports-dir>... > /tmp/seconds.edn
//   mv /tmp/seconds.edn .github/crac/test-seconds.edn
//
// Each directory holds the JUnit reports of one job, in any subdirectories. They come from:
//   - a run of the `Profile Backend` workflow, whose artifact is named after the job, for example
//     `profile-be-tests-java-25-ee-app-db-1`. Ordinary CI runs do not upload their reports.
//   - a local run of the job, which writes them to target/junit.
//
// This writes the whole file anew, so pass the reports of every job that runs as copies (those with `crac-copies` in
// backend.yml). With several runs of a job, a namespace gets the median of its times.
import { readFileSync, readdirSync } from "fs";
import { join } from "path";

const HEADER = `;; Seconds that each test namespace takes. Only the proportions matter, and a missing namespace still runs.
;; Written by .github/scripts/backend-test-seconds.ts, which says how to refresh it.
`;

// The time of a <testsuite> is that of the whole namespace, from its start to its end. Its tests that run in parallel
// overlap, so the times of its <testcase>s do not add up to that.
const SUITE = /<testsuite name="([^"]+)" time="([\d.E-]+)"/;

const median = (numbers: number[]) =>
  numbers.sort((a, b) => a - b)[Math.floor(numbers.length / 2)];

export const backendTestSeconds = (runs: string[]): string => {
  if (runs.length === 0) {
    throw new Error("Name at least one directory of test reports");
  }
  const seconds = new Map<string, number[]>();
  for (const run of runs) {
    const suites = readdirSync(run, { recursive: true, encoding: "utf8" })
      .filter((file) => file.endsWith(".xml"))
      .flatMap((file) => {
        const match = readFileSync(join(run, file), "utf8").match(SUITE);
        return match ? [{ name: match[1], time: Number(match[2]) }] : [];
      });
    if (suites.length === 0) {
      throw new Error(`There are no test reports in ${run}`);
    }
    suites.forEach(({ name, time }) =>
      seconds.set(name, [...(seconds.get(name) ?? []), time]),
    );
  }
  const entries = [...seconds]
    .sort(([a], [b]) => (a < b ? -1 : 1))
    .map(([name, times]) => `${name} ${median(times).toFixed(1)}`);
  return `${HEADER}{${entries.join("\n ")}}\n`;
};

if (require.main === module) {
  process.stdout.write(backendTestSeconds(process.argv.slice(2)));
}
