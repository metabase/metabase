import type {
  DataTestId,
  DataTestRunId,
  DataTestRunStatus,
} from "metabase-types/api";

export type DataTestRunListParams = {
  page?: number;
  statuses?: DataTestRunStatus[];
  startTime?: string;
  endTime?: string;
};

export function dataTestRuns(
  testUrl: string,
  { page, statuses, startTime, endTime }: DataTestRunListParams = {},
) {
  const searchParams = new URLSearchParams();
  if (page !== undefined) {
    searchParams.set("page", String(page));
  }
  statuses?.forEach((status) => {
    searchParams.append("statuses", status);
  });
  if (startTime !== undefined) {
    searchParams.set("start-time", startTime);
  }
  if (endTime !== undefined) {
    searchParams.set("end-time", endTime);
  }
  const queryString = searchParams.toString();
  const baseUrl = `${testUrl}/runs`;
  return queryString.length > 0 ? `${baseUrl}?${queryString}` : baseUrl;
}

export function dataTestList(subjectUrl: string) {
  return `${subjectUrl}/tests`;
}

export function dataTest(subjectUrl: string, testId: DataTestId) {
  return `${dataTestList(subjectUrl)}/${testId}`;
}

export function dataTestRun(testUrl: string, runId: DataTestRunId) {
  return `${testUrl}/runs/${runId}`;
}

export function newDataTest(testListUrl: string) {
  return `${testListUrl}/new`;
}

export function dataTestEdit(testUrl: string) {
  return `${testUrl}/edit`;
}
