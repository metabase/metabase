import type { SkipToken } from "@reduxjs/toolkit/query";
import type { ComponentType } from "react";

import type * as Urls from "metabase/urls";
import type {
  ActionTest,
  CardTest,
  DataTestDatabaseRefusal,
  DataTestId,
  DataTestRun,
  DataTestType,
  IconName,
  MeasureTest,
  ReadableTestSuiteMember,
  RunTransformTestResponse,
  SegmentTest,
  TransformTest,
} from "metabase-types/api";

/** The fields of a test that the pages of every test type show. */
export type DataTest = {
  id: DataTestId;
  name: string;
  expectations: readonly unknown[];
  last_run: DataTestRun | null;
  database_refusal: DataTestDatabaseRefusal | null;
};

/** The id of the entity a test checks, such as a transform. */
export type DataTestSubjectId = number;

/** The test of each test type, as its API returns it. */
export type DataTestByType = {
  transform: TransformTest;
  card: CardTest;
  segment: SegmentTest;
  action: ActionTest;
  measure: MeasureTest;
};

export type DataTestTab = "overview" | "runs";

export type DataTestQueryResult<T> = {
  data?: T;
  currentData?: T;
  isLoading: boolean;
  isFetching: boolean;
  error?: unknown;
};

export type DataTestRunResult = Pick<RunTransformTestResponse, "status">;

export type DataTestRunMutation = readonly [
  (testId: DataTestId) => PromiseLike<{
    data?: DataTestRunResult;
    error?: unknown;
  }>,
  { isLoading: boolean },
];

export type DataTestUrls<T extends DataTest> = {
  getTestUrl: (test: T) => string;
  getTestRunsUrl: (test: T, params?: Urls.DataTestRunListParams) => string;
};

export type DataTestReadOnlyResult = {
  readOnly: boolean;
  isLoading: boolean;
  error?: unknown;
};

/**
 * What the generic data test pages need from one test type: its API hooks,
 * URLs, permissions, copy, and the parts of its pages that show
 * type-specific data.
 */
export type DataTestTypeDefinition<T extends DataTest> = {
  useGetTestQuery: (
    testId: DataTestId | SkipToken,
    options?: { pollingInterval?: number },
  ) => DataTestQueryResult<T>;
  useListTestsQuery: (
    subjectId: DataTestSubjectId | SkipToken,
  ) => DataTestQueryResult<T[]>;
  useRunTestMutation: (options?: {
    fixedCacheKey?: string;
  }) => DataTestRunMutation;
  useReadOnly: (opts: {
    subjectId: DataTestSubjectId | SkipToken;
    tests: readonly T[];
  }) => DataTestReadOnlyResult;
  getSubjectId: (test: T) => DataTestSubjectId;
  useTestUrls: () => DataTestUrls<T>;
  useListAllTestsQuery: () => DataTestQueryResult<T[]>;
  getSuiteMemberUrl: (member: ReadableTestSuiteMember) => string | undefined;
  useSubjectName: (subjectId: DataTestSubjectId) => string | undefined;
  testType: DataTestType;
  icon: IconName;
  getTypeLabel: () => string;
  getTypePluralLabel: () => string;
  getListLabel: () => string;
  getRunDescription: () => string;
  SubjectLink: ComponentType<{ test: T }>;
  TestDefinition: ComponentType<{ test: T }>;
};

export type DataTestTypeDefinitions = {
  [K in DataTestType]: DataTestTypeDefinition<DataTestByType[K]>;
};
