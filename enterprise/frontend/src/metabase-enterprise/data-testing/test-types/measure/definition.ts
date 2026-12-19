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

function getMeasureOpts(test: MeasureTest) {
  return { id: test.measure_id, name: test.measure?.name };
}

function useMeasureTestUrlsByTest() {
  return useTableItemTestUrlsByTest("measure", getMeasureOpts);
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
    t`Runs the measure on the test data and checks the value it computes. The real tables aren't touched.`,
  SubjectLink: MeasureLink,
  TestDefinition: MeasureTestDefinition,
};
