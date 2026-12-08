import { t } from "ttag";

import { skipToken, useGetMeasureQuery, useGetTableQuery } from "metabase/api";
import { useListDatabasesQuery } from "metabase/api/database";
import { hasNativeWritePermissions } from "metabase/common/utils/database";
import {
  useGetMeasureTestQuery,
  useListMeasureTestsQuery,
  useRunMeasureTestMutation,
} from "metabase-enterprise/api";
import type { MeasureId, MeasureTest } from "metabase-types/api";

import type {
  DataTestReadOnlyResult,
  DataTestTypeDefinition,
} from "../../types";
import { MeasureLink, useTableItemTestUrlsByTest } from "../table-item";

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

function useMeasureReadOnly({
  subjectId: measureId,
}: {
  subjectId: MeasureId | typeof skipToken;
}): DataTestReadOnlyResult {
  const {
    data: measure,
    isLoading: isLoadingMeasure,
    error: measureError,
  } = useGetMeasureQuery(measureId);
  const {
    data: table,
    isLoading: isLoadingTable,
    error: tableError,
  } = useGetTableQuery(measure ? { id: measure.table_id } : skipToken);
  const {
    data: databases,
    isLoading: isLoadingDatabases,
    error: databasesError,
  } = useListDatabasesQuery();
  const database = databases?.data.find(
    (database) => database.id === table?.db_id,
  );

  return {
    readOnly:
      !measure ||
      measure.archived ||
      !database ||
      !hasNativeWritePermissions(database),
    isLoading: isLoadingMeasure || isLoadingTable || isLoadingDatabases,
    error: measureError ?? tableError ?? databasesError,
  };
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
  useReadOnly: useMeasureReadOnly,
  getSubjectId: getMeasureId,
  useTestUrls: useMeasureTestUrlsByTest,
  testType: "measure",
  getListLabel: () => t`Tests`,
  getRunDescription: () =>
    t`Runs the measure on the test data and checks the value it computes. The real tables aren't touched.`,
  SubjectLink: MeasureLink,
  TestDefinition: MeasureTestDefinition,
};
