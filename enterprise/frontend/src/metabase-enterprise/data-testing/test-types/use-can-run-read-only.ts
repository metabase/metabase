import type {
  ActionTest,
  CardTest,
  MeasureTest,
  SegmentTest,
  TransformTest,
} from "metabase-types/api";

import type { DataTestReadOnlyResult } from "../types";

type RunnableTest = Pick<
  ActionTest | CardTest | MeasureTest | SegmentTest | TransformTest,
  "can_run"
>;

export function useCanRunReadOnly({
  tests,
}: {
  tests: readonly RunnableTest[];
}): DataTestReadOnlyResult {
  return { readOnly: !tests.some((test) => test.can_run), isLoading: false };
}
