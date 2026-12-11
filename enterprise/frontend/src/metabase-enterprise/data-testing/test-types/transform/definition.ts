import { t } from "ttag";

import { skipToken, useGetTransformQuery } from "metabase/api";
import { useTransformPermissions } from "metabase/transforms/hooks/use-transform-permissions";
import * as Urls from "metabase/urls";
import {
  useCreateTransformTestMutation,
  useDeleteTransformTestMutation,
  useGetTransformTestQuery,
  useListTransformTestsQuery,
  useRunTransformTestMutation,
  useUpdateTransformTestMutation,
} from "metabase-enterprise/api";
import type { TransformId, TransformTest } from "metabase-types/api";

import type {
  DataTestCanEditResult,
  DataTestReadOnlyResult,
  DataTestTypeDefinition,
  DataTestUrls,
} from "../../types";
import {
  getDataTestMutationHooks,
  getDataTestRequestWithNow,
} from "../mutations";

import { TransformLink } from "./TransformLink";
import { TransformTestDefinition } from "./TransformTestDefinition";

function useListTransformTestsBySubjectQuery(
  transformId: TransformId | typeof skipToken,
) {
  return useListTransformTestsQuery(
    transformId === skipToken ? skipToken : { "transform-id": transformId },
  );
}

function useTransformReadOnly({
  subjectId: transformId,
}: {
  subjectId: TransformId | typeof skipToken;
}): DataTestReadOnlyResult {
  const {
    data: transform,
    isLoading: isLoadingTransform,
    error: transformError,
  } = useGetTransformQuery(transformId);
  const { readOnly, isLoadingDatabases, databasesError } =
    useTransformPermissions({ transform });

  return {
    readOnly: readOnly ?? false,
    isLoading: isLoadingTransform || isLoadingDatabases,
    error: transformError ?? databasesError,
  };
}

const TRANSFORM_TEST_URLS: DataTestUrls<TransformTest> = {
  getTestUrl: (test) => Urls.transformTest(test.transform_id, test.id),
  getTestRunsUrl: (test, params) =>
    Urls.transformTestRuns(test.transform_id, test.id, params),
  getTestListUrl: (transformId) => Urls.transformTestList(transformId),
  getNewTestUrl: (transformId) =>
    Urls.newDataTest(Urls.transformTestList(transformId)),
  getEditTestUrl: (test) =>
    Urls.dataTestEdit(Urls.transformTest(test.transform_id, test.id)),
};

const transformTestMutations = getDataTestMutationHooks({
  useCreateMutation: useCreateTransformTestMutation,
  useUpdateMutation: useUpdateTransformTestMutation,
  useDeleteMutation: useDeleteTransformTestMutation,
  getCreateRequest: (transformId, values) => ({
    transform_id: transformId,
    ...getDataTestRequestWithNow(values),
  }),
  getUpdateRequest: (id, values) => ({
    id,
    ...getDataTestRequestWithNow(values),
  }),
});

function useTransformCanEditTests(
  transformId: TransformId | typeof skipToken,
): DataTestCanEditResult {
  const {
    data: transform,
    isLoading: isLoadingTransform,
    error: transformError,
  } = useGetTransformQuery(transformId);
  const { readOnly, isLoadingDatabases, databasesError } =
    useTransformPermissions({ transform });

  return {
    canEdit: readOnly === false,
    isLoading: isLoadingTransform || isLoadingDatabases,
    error: transformError ?? databasesError,
  };
}

export const transformTestDefinition: DataTestTypeDefinition<TransformTest> = {
  useGetTestQuery: useGetTransformTestQuery,
  useListTestsQuery: useListTransformTestsBySubjectQuery,
  useRunTestMutation: useRunTransformTestMutation,
  useReadOnly: useTransformReadOnly,
  useCanEditTests: useTransformCanEditTests,
  getSubjectId: (test) => test.transform_id,
  useTestUrls: () => TRANSFORM_TEST_URLS,
  testType: "transform",
  getListLabel: () => t`Transform tests`,
  getRunDescription: () =>
    t`Runs the transform on the test data and checks its output. The real tables aren't touched.`,
  SubjectLink: TransformLink,
  TestDefinition: TransformTestDefinition,
  ...transformTestMutations,
  editor: {
    getNowDescription: () =>
      t`The transform reads this as the current time, so relative dates, such as "last 30 days", count from it. Transforms written in SQL can't use it. SQL in this test's inputs and checks reads the real current time.`,
    hasParameters: false,
    checkKinds: ["rows", "sql", "empty"],
    getInputsDescription: () =>
      t`The transform reads this test data instead of the real tables.`,
    getChecksLabel: () => t`Output`,
    getChecksDescription: () =>
      t`Checks on the table this transform writes. In SQL, refer to it by the transform's target table name.`,
    getDefaultCheckColumns: () => [{ name: "id", cast_type: "integer" }],
    getCheckSqlPlaceholder: () =>
      "SELECT * FROM orders_summary WHERE id IS NULL",
  },
};
