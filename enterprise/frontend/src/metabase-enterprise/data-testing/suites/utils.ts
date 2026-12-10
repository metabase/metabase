import { t } from "ttag";

import { getErrorStatus, isNetworkError } from "metabase/api/client";
import { findErrorMessage } from "metabase/api/utils";
import type {
  IconName,
  TestSuiteLastRun,
  TestSuiteMemberStatus,
  TestSuiteRunMemberStatus,
  TestSuiteRunStoredMember,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards/common";

const TEST_TYPE_ICONS: Record<string, IconName> = {
  transform: "transform",
  card: "metric",
  segment: "segment",
  action: "bolt",
  measure: "ruler",
};

export function getTestTypeIcon(testType: string): IconName {
  return TEST_TYPE_ICONS[testType] ?? "test_tube";
}

export function getTestTypeLabel(testType: string): string {
  switch (testType) {
    case "transform":
      return t`Transform test`;
    case "card":
      return t`Metric test`;
    case "segment":
      return t`Segment test`;
    case "action":
      return t`Action test`;
    case "measure":
      return t`Measure test`;
    default:
      return t`Test`;
  }
}

export function getUnavailableTestName(
  status: TestSuiteMemberStatus | undefined,
) {
  switch (status) {
    case "unreadable":
      return t`A test you can't see`;
    case undefined:
      return t`A test that's no longer in this suite`;
    default:
      return t`Missing test`;
  }
}

export function isRunInProgress(
  run: Pick<TestSuiteLastRun, "status"> | null | undefined,
) {
  return run?.status === "started";
}

export function formatSuiteMemberResult(status: TestSuiteRunMemberStatus) {
  switch (status) {
    case "passed":
      return t`Passed`;
    case "failed":
      return t`Failed`;
    case "refused":
      return t`Couldn't run`;
    case "error":
      return t`Error`;
    case "forbidden":
      return t`No access`;
    case "missing":
      return t`Missing`;
  }
}

export function isFailedSuiteMemberResult(status: TestSuiteRunMemberStatus) {
  return status === "failed" || status === "refused" || status === "error";
}

export function formatPassedCount(
  members: TestSuiteRunStoredMember[] | null,
): string | null {
  if (members == null) {
    return null;
  }
  const passedCount = members.filter(
    (member) => member.status === "passed",
  ).length;
  return t`${passedCount} of ${members.length}`;
}

export function getSuiteRunErrorMessage(error: unknown) {
  if (isNetworkError(error)) {
    return t`The suite run failed because the server couldn't be reached. Check that the server is running, and look at the suite's runs before you try again.`;
  }
  const serverMessage =
    isObject(error) && isObject(error.data)
      ? findErrorMessage(error.data)
      : undefined;
  if (serverMessage !== undefined) {
    return t`The suite run failed: ${serverMessage}`;
  }
  const status = getErrorStatus(error);
  return status !== undefined
    ? t`The suite run failed with a server error (${status}). Check the suite's runs before you try again.`
    : t`The suite run failed. Check the suite's runs before you try again.`;
}
