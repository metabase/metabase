import { t } from "ttag";

import { skipToken } from "metabase/api";
import {
  useGetMeasureTestQuery,
  useListMeasureTestsQuery,
  useRunMeasureTestMutation,
} from "metabase-enterprise/api";
import type { MeasureId, MeasureTest } from "metabase-types/api";

import type { DataTestTypeDefinition } from "../../types";
import { MeasureLink, useTableItemTestUrlsByTest } from "../table-item";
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

export const measureTestDefinition: DataTestTypeDefinition<MeasureTest> = {
  useGetTestQuery: useGetMeasureTestQuery,
  useListTestsQuery: useListMeasureTestsBySubjectQuery,
  useRunTestMutation: useRunMeasureTestMutation,
  useReadOnly: useCanRunReadOnly,
  getSubjectId: getMeasureId,
  useTestUrls: useMeasureTestUrlsByTest,
  testType: "measure",
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the measure on the test data, in place of the tables it reads, and checks the value it computes.`,
  SubjectLink: MeasureLink,
  TestDefinition: MeasureTestDefinition,
};
