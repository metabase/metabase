import { t } from "ttag";

import { skipToken } from "metabase/api";
import {
  useGetSegmentTestQuery,
  useListSegmentTestsQuery,
  useRunSegmentTestMutation,
} from "metabase-enterprise/api";
import type { SegmentId, SegmentTest } from "metabase-types/api";

import type { DataTestTypeDefinition } from "../../types";
import { SegmentLink, useTableItemTestUrlsByTest } from "../table-item";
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

export const segmentTestDefinition: DataTestTypeDefinition<SegmentTest> = {
  useGetTestQuery: useGetSegmentTestQuery,
  useListTestsQuery: useListSegmentTestsBySubjectQuery,
  useRunTestMutation: useRunSegmentTestMutation,
  useReadOnly: useCanRunReadOnly,
  getSubjectId: getSegmentId,
  useTestUrls: useSegmentTestUrlsByTest,
  testType: "segment",
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the segment on the test data, in place of the tables it reads, and checks the rows it matches.`,
  SubjectLink: SegmentLink,
  TestDefinition: SegmentTestDefinition,
};
