// Writes the time that each backend test namespace takes, from the JUnit reports of runs that passed.
// A job that runs as copies of one JVM (run-backend-test-copies.sh) divides its tests by these times.
//
//   bun .github/scripts/backend-test-seconds.ts <reports-dir>... > .github/crac/test-seconds.edn
//
// Each directory holds the reports of one run, such as target/junit, in any subdirectories. A namespace gets the
// median of its times. Only their proportions matter, so the runs may come from any machine.
import { readFileSync, readdirSync } from "fs";
import { join } from "path";

const HEADER = `;; Seconds that each test namespace takes, by which a CI job divides its tests between copies of one JVM.
;; Only the proportions matter. A namespace that is missing here still runs.
;; Written by .github/scripts/backend-test-seconds.ts.
`;

// The time of a <testsuite> is that of the whole namespace, from its start to its end. Its tests that run in parallel
// overlap, so the times of its <testcase>s do not add up to that.
const SUITE = /<testsuite name="([^"]+)" time="([\d.E-]+)"/;

const median = (numbers: number[]) =>
  numbers.sort((a, b) => a - b)[Math.floor((numbers.length - 1) / 2)];

export const backendTestSeconds = (runs: string[]): string => {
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
