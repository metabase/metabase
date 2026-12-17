import type { DataTestByType } from "metabase-enterprise/data-testing/types";
import type { DataTestRunDetail, DataTestType } from "metabase-types/api";

type FailureOptions = {
  testType: DataTestType;
  test: Pick<
    DataTestByType[DataTestType],
    "id" | "entity_id" | "name" | "last_run"
  >;
  run: DataTestRunDetail;
};

export function getReadableFailure({ testType, test, run }: FailureOptions) {
  const { last_run: latest } = test;
  if (
    !test.name.trim() ||
    !test.entity_id ||
    !/^[\w-]{1,128}$/.test(test.entity_id) ||
    latest?.id !== run.id ||
    latest.test_type !== testType ||
    latest.test_id !== test.id ||
    latest.status !== "failed" ||
    run.test_type !== testType ||
    run.test_id !== test.id
  ) {
    return null;
  }

  const { result } = run;
  if (
    run.can_read_result !== true ||
    run.status !== "failed" ||
    result === null ||
    !("expectations" in result) ||
    result.status !== "failed"
  ) {
    return null;
  }

  const failedExpectations = result.expectations
    .filter(({ status }) => status === "failed")
    .map(({ name }) => name);
  return failedExpectations.length > 0
    ? { testName: test.name, testEntityId: test.entity_id, failedExpectations }
    : null;
}
