// React keeps its work phase in module state, and an error that escapes its
// commit phase leaves that state set. React stays loaded between spec files, so
// every later render in the worker then fails.
import { requireFromRoot } from "../jest-config.ts";

type ReactDom = { flushSync: (callback: () => void) => void };

const FLUSH_DURING_WORK = "flushSync was called from inside a lifecycle method";

/**
 * Whether React still believes that it is rendering or committing. Nothing
 * of React runs when the runner asks, so that state can only be left over.
 */
export function isReactStuck(): boolean {
  const reactDom: unknown =
    requireFromRoot.cache[requireFromRoot.resolve("react-dom")]?.exports;
  if (!isReactDom(reactDom)) {
    return false;
  }
  // When React is not stuck, the first flush runs the work that is pending.
  // Its console messages go to the console, and an error that it throws goes
  // to stderr without failing a test. That work can call flushSync from a
  // lifecycle and print the same warning, and a throw from it can leave React
  // stuck, so only the second flush, with no work left, decides.
  const consoleError = console.error;
  let warned = false;
  console.error = (...args: unknown[]) => {
    if (String(args[0]).includes(FLUSH_DURING_WORK)) {
      warned = true;
    } else {
      consoleError.apply(console, args);
    }
  };
  try {
    flushReportingErrors(reactDom);
    warned = false;
    flushReportingErrors(reactDom);
  } finally {
    console.error = consoleError;
  }
  return warned;
}

function flushReportingErrors(reactDom: ReactDom): void {
  try {
    reactDom.flushSync(() => {});
  } catch (error) {
    process.stderr.write(
      `[harness] Pending React work threw during the check for stuck React: ${error instanceof Error ? error.stack : String(error)}\n`,
    );
  }
}

function isReactDom(value: unknown): value is ReactDom {
  return (
    typeof value === "object" &&
    value !== null &&
    "flushSync" in value &&
    typeof value.flushSync === "function"
  );
}
