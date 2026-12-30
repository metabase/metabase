import type { RunTransformTestResponse } from "./data-test";
import type { DatabaseId } from "./database";
import type { PaginationRequest, PaginationResponse } from "./pagination";
import type { UserId, UserInfo } from "./user";

export const DATA_TEST_TYPES = [
  "transform",
  "card",
  "segment",
  "action",
  "measure",
] as const;
export type DataTestType = (typeof DATA_TEST_TYPES)[number];
export type DataTestId = number;
export type DataTestRunId = number;

export const DATA_TEST_RUN_STATUSES = [
  "started",
  "passed",
  "failed",
  "error",
  "timeout",
] as const;
export type DataTestRunStatus = (typeof DATA_TEST_RUN_STATUSES)[number];

export type DataTestRun = {
  id: DataTestRunId;
  test_type: DataTestType;
  test_id: DataTestId | null;
  initiated_by: UserId | null;
  database_id: DatabaseId | null;
  start_time: string;
  end_time: string | null;
  status: DataTestRunStatus;
  last_heartbeat: string;
};

export type DataTestRunUser = Pick<
  UserInfo,
  "id" | "email" | "first_name" | "last_name"
> & {
  common_name?: string | null;
};

export type DataTestRunWithUser = DataTestRun & {
  initiated_by_user: DataTestRunUser | null;
};

export type DataTestRunRefusal = {
  message: string;
  "error-code": string;
};

export type DataTestRunStoredResult =
  | RunTransformTestResponse
  | DataTestRunRefusal;

export type DataTestRunDetail = DataTestRunWithUser & {
  result: DataTestRunStoredResult | null;
  can_read_result: boolean;
};

export type ListDataTestRunsRequest = {
  "test-type": DataTestType;
  "test-id"?: DataTestId;
  statuses?: DataTestRunStatus[];
  "start-time"?: string;
  "end-time"?: string;
} & PaginationRequest;

export type ListDataTestRunsResponse = {
  data: DataTestRunWithUser[];
} & PaginationResponse;
