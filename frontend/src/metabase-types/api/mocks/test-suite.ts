import type {
  ListTestSuiteRunsResponse,
  ReadableTestSuiteMember,
  TestSuite,
  TestSuiteLastRun,
  TestSuiteRun,
  TestSuiteRunStoredMember,
  UnavailableTestSuiteMember,
} from "metabase-types/api";

import { createMockDataTestRunUser } from "./data-test-run";

export function createMockTestSuiteMember(
  opts?: Partial<ReadableTestSuiteMember>,
): ReadableTestSuiteMember {
  return {
    test_type: "transform",
    test_entity_id: "transform-test-1",
    position: 0,
    status: "readable",
    test_id: 1,
    name: "Test",
    subject_id: 1,
    ...opts,
  };
}

export function createMockUnavailableTestSuiteMember(
  opts?: Partial<UnavailableTestSuiteMember>,
): UnavailableTestSuiteMember {
  return {
    test_type: "transform",
    test_entity_id: "transform-test-1",
    position: 0,
    status: "missing",
    ...opts,
  };
}

export function createMockTestSuiteLastRun(
  opts?: Partial<TestSuiteLastRun>,
): TestSuiteLastRun {
  return {
    id: 1,
    status: "passed",
    start_time: "2026-01-01T00:00:00Z",
    end_time: "2026-01-01T00:00:02Z",
    ...opts,
  };
}

export function createMockTestSuite(opts?: Partial<TestSuite>): TestSuite {
  return {
    id: 1,
    entity_id: "test-suite-1",
    name: "Suite",
    description: null,
    creator_id: 1,
    created_at: "2026-01-01T00:00:00Z",
    updated_at: "2026-01-01T00:00:00Z",
    members: [],
    last_run: null,
    ...opts,
  };
}

export function createMockTestSuiteRunStoredMember(
  opts?: Partial<TestSuiteRunStoredMember>,
): TestSuiteRunStoredMember {
  return {
    test_type: "transform",
    test_entity_id: "transform-test-1",
    position: 0,
    status: "passed",
    data_test_run_id: 1,
    ...opts,
  };
}

export function createMockTestSuiteRun(
  opts?: Partial<TestSuiteRun>,
): TestSuiteRun {
  return {
    id: 1,
    suite_id: 1,
    initiated_by: 1,
    status: "passed",
    start_time: "2026-01-01T00:00:00Z",
    end_time: "2026-01-01T00:00:02Z",
    last_heartbeat: "2026-01-01T00:00:02Z",
    members: [],
    initiated_by_user: createMockDataTestRunUser(),
    ...opts,
  };
}

export function createMockListTestSuiteRunsResponse(
  runs: TestSuiteRun[],
): ListTestSuiteRunsResponse {
  return { data: runs, limit: 20, offset: 0, total: runs.length };
}
