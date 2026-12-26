// The order in which the pool hands out the spec files.

// jest runs the files that failed last time first, then the slowest. On a
// large run that starts the heaviest files together in workers that have not
// warmed up, and path order is faster. On a smaller run jest's order is
// faster, because no slow file starts last.
const PATH_ORDER_MIN_FILES_PER_WORKER = 100;

type RunOrderConfig = {
  maxWorkers: number;
  testSequencer: string;
};

// A test sequencer of the user's own sets the order itself.
export function runOrder(
  files: readonly string[],
  { maxWorkers, testSequencer }: RunOrderConfig,
): readonly string[] {
  const hasOwnSequencer = !/[\\/]@jest[\\/]test-sequencer[\\/]/.test(
    testSequencer,
  );
  const isLargeRun =
    files.length > PATH_ORDER_MIN_FILES_PER_WORKER * maxWorkers;
  return isLargeRun && !hasOwnSequencer ? [...files].sort() : files;
}
