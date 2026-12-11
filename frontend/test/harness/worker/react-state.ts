// React keeps its work phase in module state, and an error that escapes its
// commit phase leaves that state set. React stays loaded between spec files, so
// every later render in the worker then fails.
import { requireFromRoot } from "../jest-config.ts";

type ReactDom = {
  flushSync: (callback: () => void) => void;
};

type ReactState = {
  isStuck: boolean;
  /**
   * What the work that was pending threw when the check ran it.
   */
  pendingWorkFailure: { error: unknown } | null;
};

const FLUSH_DURING_WORK = "flushSync was called from inside a lifecycle method";
const REACT_DOM_PATH = requireFromRoot.resolve("react-dom");

/**
 * Whether React still believes that it is rendering or committing. Nothing
 * of React runs when the runner asks, so that state can only be left over.
 */
export function inspectReact(): ReactState {
  const reactDom: unknown = requireFromRoot.cache[REACT_DOM_PATH]?.exports;
  if (!isReactDom(reactDom)) {
    return { isStuck: false, pendingWorkFailure: null };
  }
  // When React is not stuck, the first flush runs the work that is pending.
  // Its console messages go to the console, and what it throws goes to the
  // caller. That work can call flushSync from a lifecycle and print the same
  // warning, and a throw from it can leave React stuck, so only the second
  // flush, with no work left, decides.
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
    const pendingWorkFailure = flush(reactDom);
    warned = false;
    flush(reactDom);
    return { isStuck: warned, pendingWorkFailure };
  } finally {
    console.error = consoleError;
  }
}

function flush(reactDom: ReactDom): { error: unknown } | null {
  try {
    reactDom.flushSync(() => {});
    return null;
  } catch (error) {
    return { error };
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
