import { t } from "ttag";

import { skipToken } from "metabase/api";
import { modelIconMap } from "metabase/common/utils/icon";
import {
  useGetSegmentTestQuery,
  useListSegmentTestsQuery,
  useRunSegmentTestMutation,
} from "metabase-enterprise/api";
import type {
  ReadableTestSuiteMember,
  SegmentId,
  SegmentTest,
} from "metabase-types/api";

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

function getSegmentOpts(test: SegmentTest) {
  return { id: test.segment_id, name: test.segment?.name };
}

function useSegmentTestUrlsByTest() {
  return useTableItemTestUrlsByTest("segment", getSegmentOpts);
}

function getSegmentSuiteMemberUrl(member: ReadableTestSuiteMember) {
  return getTableItemTestUrlOutsideSubject(
    "segment",
    member.table ?? null,
    member.subject_id,
    member.test_id,
  );
}

function useSegmentName(segmentId: SegmentId) {
  return useTableItemName("segment", segmentId);
}

export const segmentTestDefinition: DataTestTypeDefinition<SegmentTest> = {
  useGetTestQuery: useGetSegmentTestQuery,
  useListTestsQuery: useListSegmentTestsBySubjectQuery,
  useRunTestMutation: useRunSegmentTestMutation,
  useReadOnly: useCanRunReadOnly,
  getSubjectId: getSegmentId,
  useTestUrls: useSegmentTestUrlsByTest,
  getSuiteMemberUrl: getSegmentSuiteMemberUrl,
  useSubjectName: useSegmentName,
  testType: "segment",
  icon: modelIconMap.segment,
  getTypeLabel: () => t`Segment test`,
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the segment on the test data, in place of the tables it reads, and checks the rows it matches.`,
  SubjectLink: SegmentLink,
  TestDefinition: SegmentTestDefinition,
};
