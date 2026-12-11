import { t } from "ttag";

import { skipToken } from "metabase/api";
import {
  useCreateMeasureTestMutation,
  useDeleteMeasureTestMutation,
  useGetMeasureTestQuery,
  useListMeasureTestsQuery,
  useRunMeasureTestMutation,
  useUpdateMeasureTestMutation,
} from "metabase-enterprise/api";
import type { MeasureId, MeasureTest } from "metabase-types/api";

import type { DataTestTypeDefinition } from "../../types";
import {
  getDataTestMutationHooks,
  getDataTestRequestWithNow,
} from "../mutations";
import {
  MeasureLink,
  useTableItemCanEditTests,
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

const measureTestMutations = getDataTestMutationHooks({
  useCreateMutation: useCreateMeasureTestMutation,
  useUpdateMutation: useUpdateMeasureTestMutation,
  useDeleteMutation: useDeleteMeasureTestMutation,
  getCreateRequest: (subjectId, values) => ({
    measure_id: subjectId,
    ...getDataTestRequestWithNow(values),
  }),
  getUpdateRequest: (id, values) => ({
    id,
    ...getDataTestRequestWithNow(values),
  }),
});

function useMeasureCanEditTests(measureId: MeasureId | typeof skipToken) {
  return useTableItemCanEditTests("measure", measureId);
}

export const measureTestDefinition: DataTestTypeDefinition<MeasureTest> = {
  useGetTestQuery: useGetMeasureTestQuery,
  useListTestsQuery: useListMeasureTestsBySubjectQuery,
  useRunTestMutation: useRunMeasureTestMutation,
  useReadOnly: useCanRunReadOnly,
  useCanEditTests: useMeasureCanEditTests,
  getSubjectId: getMeasureId,
  useTestUrls: useMeasureTestUrlsByTest,
  testType: "measure",
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the measure on the test data and checks the value it computes. The real tables aren't touched.`,
  SubjectLink: MeasureLink,
  TestDefinition: MeasureTestDefinition,
  ...measureTestMutations,
  editor: {
    getNowDescription: () =>
      t`The measure reads this as the current time, so relative dates, such as "last 30 days", count from it. SQL written in this test reads the real current time.`,
    hasParameters: false,
    checkKinds: ["rows", "sql", "empty"],
    getInputsDescription: () =>
      t`The measure reads this test data instead of the real tables.`,
    getChecksLabel: () => t`Output`,
    getChecksDescription: () =>
      t`Checks on the value the measure computes: one row with one column named "result". In SQL, write {{output}} for that row.`,
    getDefaultCheckColumns: () => [{ name: "result", cast_type: "numeric" }],
    getCheckSqlPlaceholder: () => "SELECT * FROM {{output}} WHERE result < 0",
  },
};
