import { t } from "ttag";

import { getErrorStatus, isNetworkError } from "metabase/api/client";
import { findErrorMessage } from "metabase/api/utils";
import type {
  IconName,
  TestSuiteLastRun,
  TestSuiteMember,
  TestSuiteMemberStatus,
  TestSuiteRunMemberStatus,
  TestSuiteRunStoredMember,
} from "metabase-types/api";
import { isDataTestType } from "metabase-types/guards";
import { isObject } from "metabase-types/guards/common";

import { getDataTestTypeDefinition } from "../test-types";

export function getTestTypeIcon(testType: string): IconName {
  return isDataTestType(testType)
    ? getDataTestTypeDefinition(testType).icon
    : "test_tube";
}

export function getTestTypeLabel(testType: string): string {
  return isDataTestType(testType)
    ? getDataTestTypeDefinition(testType).getTypeLabel()
    : t`Test`;
}

export function getSuiteTestKey(testType: string, testEntityId: string) {
  return `${testType}:${testEntityId}`;
}

export function getSuiteMemberName(member: TestSuiteMember | undefined) {
  return member?.status === "readable"
    ? member.name
    : getUnavailableTestName(member?.status);
}

export function getSuiteMemberUrl(member: TestSuiteMember | undefined) {
  if (member?.status !== "readable" || !isDataTestType(member.test_type)) {
    return undefined;
  }
  return getDataTestTypeDefinition(member.test_type).getSuiteMemberUrl(member);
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

function findServerErrorMessage(error: unknown) {
  return isObject(error) && isObject(error.data)
    ? findErrorMessage(error.data)
    : undefined;
}

export function getSuiteRunErrorMessage(error: unknown) {
  if (isNetworkError(error)) {
    return t`The suite run couldn't be confirmed because the connection to the server was lost. The suite may still have run: check the suite's runs before you try again.`;
  }
  const serverMessage = findServerErrorMessage(error);
  if (serverMessage !== undefined) {
    return t`Couldn't run the suite: ${serverMessage}`;
  }
  const status = getErrorStatus(error);
  return status !== undefined
    ? t`The server returned an error (${status}), so the suite run couldn't be confirmed. Check the suite's runs before you try again.`
    : t`The suite run couldn't be confirmed. Check the suite's runs before you try again.`;
}

export function getSuiteSaveErrorMessage(error: unknown) {
  const serverMessage = findServerErrorMessage(error);
  return serverMessage !== undefined
    ? t`The suite wasn't saved: ${serverMessage}`
    : t`The suite wasn't saved. Try again.`;
}

export function getSuiteDeleteErrorMessage(error: unknown) {
  const serverMessage = findServerErrorMessage(error);
  return serverMessage !== undefined
    ? t`The suite wasn't deleted: ${serverMessage}`
    : t`The suite wasn't deleted. Try again.`;
}
