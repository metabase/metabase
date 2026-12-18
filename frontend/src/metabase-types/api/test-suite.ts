import type { DataTestSubjectTable } from "./data-test";
import type {
  DataTestId,
  DataTestRunId,
  DataTestRunStatus,
  DataTestRunUser,
  DataTestType,
} from "./data-test-run";
import type { PaginationRequest, PaginationResponse } from "./pagination";
import type { UserId } from "./user";

export type TestSuiteId = number;
export type TestSuiteRunId = number;

type TestSuiteMemberRef = {
  test_type: string;
  test_entity_id: string;
  position: number;
};

export type ReadableTestSuiteMember = TestSuiteMemberRef & {
  status: "readable";
  test_id: DataTestId;
  name: string;
  subject_id: number;
  table?: DataTestSubjectTable | null;
};

export type UnavailableTestSuiteMember = TestSuiteMemberRef & {
  status: "unreadable" | "missing";
};

export type TestSuiteMember =
  | ReadableTestSuiteMember
  | UnavailableTestSuiteMember;

export type TestSuiteMemberStatus = TestSuiteMember["status"];

export type TestSuite = {
  id: TestSuiteId;
  entity_id: string;
  name: string;
  description?: string | null;
  creator_id: UserId;
  created_at: string;
  updated_at: string;
  members: TestSuiteMember[];
  last_run: TestSuiteLastRun | null;
};

export type TestSuiteLastRun = Pick<
  TestSuiteRun,
  "id" | "status" | "start_time" | "end_time"
>;

export type TestSuiteMemberRequest =
  | { test_type: DataTestType; test_id: DataTestId }
  | { test_type: string; test_entity_id: string };

export type CreateTestSuiteRequest = {
  name: string;
  description?: string | null;
  members: TestSuiteMemberRequest[];
};

export type UpdateTestSuiteRequest = {
  id: TestSuiteId;
  name?: string;
  description?: string | null;
  members?: TestSuiteMemberRequest[];
};

export type TestSuiteRunMemberStatus =
  | "passed"
  | "failed"
  | "refused"
  | "error"
  | "forbidden"
  | "missing";

export type TestSuiteRunError = {
  error_code?: string;
  message: string | null;
};

export type TestSuiteRunStoredMember = {
  test_type: string;
  test_entity_id: string;
  position: number;
  status: TestSuiteRunMemberStatus;
  data_test_run_id?: DataTestRunId;
  error?: TestSuiteRunError;
};

export type TestSuiteRunMember = TestSuiteRunStoredMember & {
  test_id?: DataTestId;
  name?: string;
};

export type TestSuiteRunStatus = DataTestRunStatus;

export type TestSuiteRun = {
  id: TestSuiteRunId;
  suite_id: TestSuiteId | null;
  initiated_by: UserId | null;
  status: TestSuiteRunStatus;
  start_time: string;
  end_time: string | null;
  last_heartbeat: string;
  members: TestSuiteRunStoredMember[] | null;
  initiated_by_user: DataTestRunUser | null;
};

export type RunTestSuiteResponse = {
  id: TestSuiteRunId;
  suite_id: TestSuiteId;
  status: "passed" | "failed" | "timeout";
  members: TestSuiteRunMember[];
};

export type GetTestSuiteRunRequest = {
  id: TestSuiteId;
  runId: TestSuiteRunId;
};

export type ListTestSuiteRunsRequest = {
  id: TestSuiteId;
} & PaginationRequest;

export type ListTestSuiteRunsResponse = {
  data: TestSuiteRun[];
} & PaginationResponse;
