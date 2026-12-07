// React keeps its work phase in module state, and an error that escapes its
// commit phase leaves that state set. React stays loaded between spec files, so
// every later render in the worker then fails.
import { createRequire } from "node:module";
import path from "node:path";

import { root } from "../jest-config.ts";

type ReactDom = { flushSync: (callback: () => void) => void };

const requireFromRoot = createRequire(path.join(root, "package.json"));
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
  // When React is not stuck, the flush runs the work that is pending. Its
  // console messages go to the console, and an error that it throws goes to
  // stderr without failing a test.
  const consoleError = console.error;
  let isStuck = false;
  console.error = (...args: unknown[]) => {
    if (String(args[0]).includes(FLUSH_DURING_WORK)) {
      isStuck = true;
    } else {
      consoleError.apply(console, args);
    }
  };
  try {
    // A throw out of React's commit is what leaves React stuck, so a flush
    // that throws is followed by one that can find that state.
    if (flushThrew(reactDom)) {
      flushThrew(reactDom);
    }
  } finally {
    console.error = consoleError;
  }
  return isStuck;
}

function flushThrew(reactDom: ReactDom): boolean {
  try {
    reactDom.flushSync(() => {});
    return false;
  } catch (error) {
    process.stderr.write(
      `[harness] Pending React work threw during the check for stuck React: ${error instanceof Error ? error.stack : String(error)}\n`,
    );
    return true;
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
