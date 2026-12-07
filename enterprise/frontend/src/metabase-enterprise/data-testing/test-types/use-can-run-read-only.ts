import type { DataTestReadOnlyResult } from "../types";

type RunnableTest = {
  can_run: boolean;
};

export function useCanRunReadOnly({
  tests,
}: {
  tests: readonly RunnableTest[];
}): DataTestReadOnlyResult {
  return { readOnly: !tests.some((test) => test.can_run) };
}
