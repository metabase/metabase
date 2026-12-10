import { t } from "ttag";

import { skipToken } from "metabase/api";
import {
  useCreateSegmentTestMutation,
  useDeleteSegmentTestMutation,
  useGetSegmentTestQuery,
  useListSegmentTestsQuery,
  useRunSegmentTestMutation,
  useUpdateSegmentTestMutation,
} from "metabase-enterprise/api";
import type { SegmentId, SegmentTest } from "metabase-types/api";

import type { DataTestTypeDefinition } from "../../types";
import {
  getDataTestMutationHooks,
  getDataTestRequestWithNow,
} from "../mutations";
import {
  SegmentLink,
  useTableItemCanEditTests,
  useTableItemTestUrlsByTest,
} from "../table-item";
import { useCanRunReadOnly } from "../use-can-run-read-only";

import { SegmentTestDefinition } from "./SegmentTestDefinition";

function useListSegmentTestsBySubjectQuery(
  segmentId: SegmentId | typeof skipToken,
) {
  return useListSegmentTestsQuery(
    segmentId === skipToken
      ? skipToken
      : { "segment-id": segmentId, "include-archived": true },
  );
}

function getSegmentId(test: SegmentTest) {
  return test.segment_id;
}

function useSegmentTestUrlsByTest() {
  return useTableItemTestUrlsByTest("segment", getSegmentId);
}

const segmentTestMutations = getDataTestMutationHooks({
  useCreateMutation: useCreateSegmentTestMutation,
  useUpdateMutation: useUpdateSegmentTestMutation,
  useDeleteMutation: useDeleteSegmentTestMutation,
  getCreateRequest: (subjectId, values) => ({
    segment_id: subjectId,
    ...getDataTestRequestWithNow(values),
  }),
  getUpdateRequest: (id, values) => ({
    id,
    ...getDataTestRequestWithNow(values),
  }),
});

function useSegmentCanEditTests(segmentId: SegmentId | typeof skipToken) {
  return useTableItemCanEditTests("segment", segmentId);
}

export const segmentTestDefinition: DataTestTypeDefinition<SegmentTest> = {
  useGetTestQuery: useGetSegmentTestQuery,
  useListTestsQuery: useListSegmentTestsBySubjectQuery,
  useRunTestMutation: useRunSegmentTestMutation,
  useReadOnly: useCanRunReadOnly,
  useCanEditTests: useSegmentCanEditTests,
  getSubjectId: getSegmentId,
  useTestUrls: useSegmentTestUrlsByTest,
  testType: "segment",
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the segment on the test data and checks the rows it matches. The real tables aren't touched.`,
  SubjectLink: SegmentLink,
  TestDefinition: SegmentTestDefinition,
  ...segmentTestMutations,
  editor: {
    getNowDescription: () =>
      t`The segment reads this as the current time, so relative dates, such as "last 30 days", count from it. SQL written in this test reads the real current time.`,
    hasParameters: false,
    checkKinds: ["rows", "sql", "empty"],
    getInputsDescription: () =>
      t`The segment reads this test data instead of the real tables.`,
    getChecksLabel: () => t`Output`,
    getChecksDescription: () =>
      t`Checks on the rows the segment matches. In SQL, write {{output}} for those rows.`,
    getDefaultCheckColumns: () => [{ name: "id", cast_type: "integer" }],
    getCheckSqlPlaceholder: () => "SELECT * FROM {{output}} WHERE id IS NULL",
  },
};
