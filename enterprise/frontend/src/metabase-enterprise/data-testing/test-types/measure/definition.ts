import { t } from "ttag";

import { skipToken } from "metabase/api";
import { modelIconMap } from "metabase/common/utils/icon";
import {
  useGetMeasureTestQuery,
  useListMeasureTestsQuery,
  useRunMeasureTestMutation,
} from "metabase-enterprise/api";
import type { MeasureId, MeasureTest } from "metabase-types/api";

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

function useListAllMeasureTestsQuery() {
  return useListMeasureTestsQuery({ "include-archived": true });
}

function getMeasureTestUrlOutsideSubject(test: MeasureTest) {
  return getTableItemTestUrlOutsideSubject(
    "measure",
    test.table,
    test.measure_id,
    test.id,
  );
}

function useMeasureName(test: MeasureTest) {
  return useTableItemName("measure", test.measure_id);
}

export const measureTestDefinition: DataTestTypeDefinition<MeasureTest> = {
  useGetTestQuery: useGetMeasureTestQuery,
  useListTestsQuery: useListMeasureTestsBySubjectQuery,
  useRunTestMutation: useRunMeasureTestMutation,
  useReadOnly: useCanRunReadOnly,
  getSubjectId: getMeasureId,
  useTestUrls: useMeasureTestUrlsByTest,
  useListAllTestsQuery: useListAllMeasureTestsQuery,
  getTestUrlOutsideSubject: getMeasureTestUrlOutsideSubject,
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
