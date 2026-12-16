import { t } from "ttag";

import { skipToken } from "metabase/api";
import { modelIconMap } from "metabase/common/utils/icon";
import {
  useGetMeasureTestQuery,
  useListMeasureTestsQuery,
  useRunMeasureTestMutation,
} from "metabase-enterprise/api";
import type {
  MeasureId,
  MeasureTest,
  ReadableTestSuiteMember,
} from "metabase-types/api";

import type { DataTestTypeDefinition } from "../../types";
import {
  MeasureLink,
  getTableItemTestUrlOutsideSubject,
  useTableItemName,
  useTableItemTestUrlsByTest,
} from "../table-item";
import { useCanRunReadOnly } from "../use-can-run-read-only";

import { MeasureTestDefinition } from "./MeasureTestDefinition";

function useListMeasureTestsBySubjectQuery(
  measureId: MeasureId | typeof skipToken,
) {
  return useListMeasureTestsQuery(
    measureId === skipToken
      ? skipToken
      : { "measure-id": measureId, "include-archived": true },
  );
}

function getMeasureId(test: MeasureTest) {
  return test.measure_id;
}

function useMeasureTestUrlsByTest() {
  return useTableItemTestUrlsByTest("measure", getMeasureId);
}

function getMeasureSuiteMemberUrl(member: ReadableTestSuiteMember) {
  return getTableItemTestUrlOutsideSubject(
    "measure",
    member.table ?? null,
    member.subject_id,
    member.test_id,
  );
}

function useMeasureName(measureId: MeasureId) {
  return useTableItemName("measure", measureId);
}

function useListAllMeasureTestsQuery() {
  return useListMeasureTestsQuery({ "include-archived": true });
}

export const measureTestDefinition: DataTestTypeDefinition<MeasureTest> = {
  useGetTestQuery: useGetMeasureTestQuery,
  useListTestsQuery: useListMeasureTestsBySubjectQuery,
  useRunTestMutation: useRunMeasureTestMutation,
  useReadOnly: useCanRunReadOnly,
  getSubjectId: getMeasureId,
  useTestUrls: useMeasureTestUrlsByTest,
  useListAllTestsQuery: useListAllMeasureTestsQuery,
  getSuiteMemberUrl: getMeasureSuiteMemberUrl,
  useSubjectName: useMeasureName,
  testType: "measure",
  icon: modelIconMap.measure,
  getTypeLabel: () => t`Measure test`,
  getTypePluralLabel: () => t`Measure tests`,
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the measure on the test data and checks the value it computes. The real tables aren't touched.`,
  SubjectLink: MeasureLink,
  TestDefinition: MeasureTestDefinition,
};
