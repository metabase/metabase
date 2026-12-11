import { t } from "ttag";

import { skipToken } from "metabase/api";
import { modelIconMap } from "metabase/common/utils/icon";
import {
  useGetSegmentTestQuery,
  useListSegmentTestsQuery,
  useRunSegmentTestMutation,
} from "metabase-enterprise/api";
import type { SegmentId, SegmentTest } from "metabase-types/api";

import type { DataTestTypeDefinition } from "../../types";
import {
  SegmentLink,
  getTableItemTestUrlOutsideSubject,
  useTableItemName,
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

function useListAllSegmentTestsQuery() {
  return useListSegmentTestsQuery({ "include-archived": true });
}

function getSegmentTestUrlOutsideSubject(test: SegmentTest) {
  return getTableItemTestUrlOutsideSubject(
    "segment",
    test.table,
    test.segment_id,
    test.id,
  );
}

function useSegmentName(test: SegmentTest) {
  return useTableItemName("segment", test.segment_id);
}

export const segmentTestDefinition: DataTestTypeDefinition<SegmentTest> = {
  useGetTestQuery: useGetSegmentTestQuery,
  useListTestsQuery: useListSegmentTestsBySubjectQuery,
  useRunTestMutation: useRunSegmentTestMutation,
  useReadOnly: useCanRunReadOnly,
  getSubjectId: getSegmentId,
  useTestUrls: useSegmentTestUrlsByTest,
  useListAllTestsQuery: useListAllSegmentTestsQuery,
  getTestUrlOutsideSubject: getSegmentTestUrlOutsideSubject,
  useSubjectName: useSegmentName,
  testType: "segment",
  icon: modelIconMap.segment,
  getTypeLabel: () => t`Segment test`,
  getTypePluralLabel: () => t`Segment tests`,
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the segment on the test data and checks the rows it matches. The real tables aren't touched.`,
  SubjectLink: SegmentLink,
  TestDefinition: SegmentTestDefinition,
};
