import { match } from "ts-pattern";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils/errors";
import type {
  DataTestId,
  DataTestRun,
  DataTestRunStatus,
  DataTestTable,
  DataTestType,
  TransformRun,
  TransformRunStatus,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

const TRANSFORM_RUN_STATUSES: Record<DataTestRunStatus, TransformRunStatus> = {
  started: "started",
  passed: "succeeded",
  failed: "failed",
  error: "failed",
  timeout: "timeout",
};

export function getTransformRunStatus(
  status: DataTestRunStatus,
): TransformRunStatus {
  return TRANSFORM_RUN_STATUSES[status];
}

export function getRunStatusInfo(
  run: DataTestRun | null,
): Pick<TransformRun, "status" | "end_time" | "message"> | null {
  if (run == null) {
    return null;
  }
  return {
    status: getTransformRunStatus(run.status),
    end_time: run.end_time,
    message: null,
  };
}

export function getTableName(table: DataTestTable) {
  return table.schema ? `${table.schema}.${table.name}` : table.name;
}

export function formatDataTestRunStatus(status: DataTestRunStatus) {
  switch (status) {
    case "started":
      return t`In progress`;
    case "passed":
      return t`Passed`;
    case "failed":
      return t`Failed`;
    case "error":
      return t`Error`;
    case "timeout":
      return t`Timeout`;
  }
}

export function isFailedDataTestRunStatus(status: DataTestRunStatus) {
  return status === "failed" || status === "error" || status === "timeout";
}

export function getRunErrorMessage(error: unknown) {
  const fallback = t`Failed to run the test`;
  // only a typed API error (a refusal or a failed run) has a code; other errors can hold a raw exception or an HTML page
  const isTypedError =
    isObject(error) && isObject(error.data) && "error-code" in error.data;
  return isTypedError ? getErrorMessage(error, fallback) : fallback;
}

export function isMeteredDataTestType(testType: DataTestType) {
  return match(testType)
    .with("transform", () => true)
    .with("card", "segment", () => false)
    .exhaustive();
}

export function getRunDataTestCacheKey(
  testType: DataTestType,
  testId: DataTestId,
) {
  return `run-${testType}-test-${testId}`;
}
