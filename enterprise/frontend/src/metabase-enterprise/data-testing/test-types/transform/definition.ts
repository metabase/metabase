import { t } from "ttag";

import { skipToken } from "metabase/api";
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
  getTestUrl: (test) => Urls.transformTest(test.transform_id, test.id),
  getTestRunsUrl: (test, params) =>
    Urls.transformTestRuns(test.transform_id, test.id, params),
};

export const transformTestDefinition: DataTestTypeDefinition<TransformTest> = {
  useGetTestQuery: useGetTransformTestQuery,
  useListTestsQuery: useListTransformTestsBySubjectQuery,
  useRunTestMutation: useRunTransformTestMutation,
  useReadOnly: useCanRunReadOnly,
  getSubjectId: (test) => test.transform_id,
  useTestUrls: () => TRANSFORM_TEST_URLS,
  testType: "transform",
  getListLabel: () => t`Transform tests`,
  getRunDescription: () =>
    t`Runs the transform on the test data, in place of the tables it reads, and checks its output.`,
  SubjectLink: TransformLink,
  TestDefinition: TransformTestDefinition,
};
