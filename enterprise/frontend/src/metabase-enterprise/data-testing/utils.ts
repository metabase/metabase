import { t } from "ttag";

import { parseTimestampWithTimezone } from "metabase/transforms/utils";
import type {
  DataTestId,
  DataTestRun,
  DataTestRunStatus,
  DataTestTable,
  DataTestType,
  TransformRun,
  TransformRunStatus,
} from "metabase-types/api";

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

export function formatDataTestRunTime(
  time: string,
  systemTimezone: string | undefined,
) {
  return parseTimestampWithTimezone(time, systemTimezone).format("lll");
}

export function isFailedDataTestRunStatus(status: DataTestRunStatus) {
  return status === "failed" || status === "error" || status === "timeout";
}

export function getRunDataTestCacheKey(
  testType: DataTestType,
  testId: DataTestId,
) {
  return `run-${testType}-test-${testId}`;
}

export function getExpectationAnchor(expectationName: string) {
  return `expectation-${encodeURIComponent(expectationName)}`;
}
