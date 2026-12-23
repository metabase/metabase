import { t } from "ttag";

import { skipToken, useGetTransformQuery } from "metabase/api";
import { modelIconMap } from "metabase/common/utils/icon";
import * as Urls from "metabase/urls";
import {
  useGetTransformTestQuery,
  useListTransformTestsQuery,
  useRunTransformTestMutation,
} from "metabase-enterprise/api";
import type { TransformId, TransformTest } from "metabase-types/api";

import type { DataTestTypeDefinition, DataTestUrls } from "../../types";
import { useCanRunReadOnly } from "../use-can-run-read-only";

import { TransformLink } from "./TransformLink";
import { TransformTestDefinition } from "./TransformTestDefinition";

function useListTransformTestsBySubjectQuery(
  transformId: TransformId | typeof skipToken,
) {
  return useListTransformTestsQuery(
    transformId === skipToken ? skipToken : { "transform-id": transformId },
  );
}

const TRANSFORM_TEST_URLS: DataTestUrls<TransformTest> = {
  getTestUrl: (test) =>
    Urls.transformTest(
      { id: test.transform_id, name: test.transform?.name },
      test.id,
    ),
  getTestRunsUrl: (test, params) =>
    Urls.transformTestRuns(
      { id: test.transform_id, name: test.transform?.name },
      test.id,
      params,
    ),
};

function useTransformName(transformId: TransformId) {
  return useGetTransformQuery(transformId).data?.name;
}

export const transformTestDefinition: DataTestTypeDefinition<TransformTest> = {
  useGetTestQuery: useGetTransformTestQuery,
  useListTestsQuery: useListTransformTestsBySubjectQuery,
  useRunTestMutation: useRunTransformTestMutation,
  useReadOnly: useCanRunReadOnly,
  getSubjectId: (test) => test.transform_id,
  useTestUrls: () => TRANSFORM_TEST_URLS,
  getSuiteMemberUrl: (member) =>
    Urls.transformTest({ id: member.subject_id }, member.test_id),
  useSubjectName: useTransformName,
  testType: "transform",
  icon: modelIconMap.transform,
  getTypeLabel: () => t`Transform test`,
  getListLabel: () => t`Transform tests`,
  getRunDescription: () =>
    t`Runs the transform on the test data, in place of the tables it reads, and checks its output.`,
  SubjectLink: TransformLink,
  TestDefinition: TransformTestDefinition,
};
