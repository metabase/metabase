import type { CardTest, MeasureTest, SegmentTest } from "metabase-types/api";

import type { DataTestReadOnlyResult } from "../types";

type RunnableTest = Pick<CardTest | MeasureTest | SegmentTest, "can_run">;

export function useCanRunReadOnly({
  tests,
}: {
  tests: readonly RunnableTest[];
}): DataTestReadOnlyResult {
  return { readOnly: !tests.some((test) => test.can_run), isLoading: false };
}
