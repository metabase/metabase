import type { SkipToken } from "@reduxjs/toolkit/query";
import type { ComponentType } from "react";

import type * as Urls from "metabase/urls";
import type {
  ActionTest,
  ActionTestParameters,
  CardTest,
  DataTestColumn,
  DataTestId,
  DataTestRequest,
  DataTestRun,
  DataTestType,
  MeasureTest,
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
  getTestListUrl: (subjectId: DataTestSubjectId) => string;
  getNewTestUrl: (subjectId: DataTestSubjectId) => string;
  getEditTestUrl: (test: T) => string;
};

export type DataTestValues = DataTestRequest & {
  now?: string | null;
  parameters?: ActionTestParameters | null;
};

type DataTestMutationResult<T> = PromiseLike<{ data?: T; error?: unknown }>;

export type DataTestCreateMutation<T extends DataTest> = readonly [
  (
    subjectId: DataTestSubjectId,
    values: DataTestValues,
  ) => DataTestMutationResult<T>,
  { isLoading: boolean },
];

export type DataTestUpdateMutation<T extends DataTest> = readonly [
  (testId: DataTestId, values: DataTestValues) => DataTestMutationResult<T>,
  { isLoading: boolean },
];

export type DataTestDeleteMutation = readonly [
  (testId: DataTestId) => DataTestMutationResult<void>,
  { isLoading: boolean },
];

export type DataTestCheckKind = "rows" | "sql" | "empty";

export type DataTestEditorOptions = {
  getNowDescription: (() => string) | null;
  hasParameters: boolean;
  checkKinds: readonly DataTestCheckKind[];
  getInputsDescription: () => string;
  getChecksLabel: () => string;
  getChecksDescription: () => string;
  getDefaultCheckColumns: () => DataTestColumn[];
  getCheckSqlPlaceholder: () => string;
};

export type DataTestCanEditResult = {
  canEdit: boolean;
  isLoading: boolean;
  error?: unknown;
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
  testType: DataTestType;
  getListLabel: () => string;
  getRunDescription: () => string;
  SubjectLink: ComponentType<{ test: T }>;
  TestDefinition: ComponentType<{ test: T }>;
  useCanEditTests: (
    subjectId: DataTestSubjectId | SkipToken,
  ) => DataTestCanEditResult;
  useCreateTestMutation: () => DataTestCreateMutation<T>;
  useUpdateTestMutation: () => DataTestUpdateMutation<T>;
  useDeleteTestMutation: () => DataTestDeleteMutation;
  editor: DataTestEditorOptions;
};

export type DataTestTypeDefinitions = {
  [K in DataTestType]: DataTestTypeDefinition<DataTestByType[K]>;
};
