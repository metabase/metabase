import { useMemo } from "react";

import { useListMeasuresQuery, useListSegmentsQuery } from "metabase/api";
import * as Urls from "metabase/urls";
import {
  useListActionTestsQuery,
  useListCardTestsQuery,
  useListMeasureTestsQuery,
  useListSegmentTestsQuery,
  useListTransformTestsQuery,
} from "metabase-enterprise/api";
import type {
  ActionTest,
  CardTest,
  DataTestId,
  Measure,
  MeasureTest,
  Segment,
  SegmentTest,
  TableId,
  TransformTest,
} from "metabase-types/api";

import {
  TABLE_ITEMS,
  type TableItemId,
  type TableItemKind,
} from "../table-items";

export type SuiteCatalogTest =
  | { testType: "transform"; test: TransformTest; url: string }
  | { testType: "card"; test: CardTest; url: string }
  | { testType: "segment"; test: SegmentTest; url: string | undefined }
  | { testType: "action"; test: ActionTest; url: string }
  | { testType: "measure"; test: MeasureTest; url: string | undefined };

export type SuiteTestCatalog = {
  getTest: (
    testType: string,
    testEntityId: string,
  ) => SuiteCatalogTest | undefined;
  isLoading: boolean;
  error: unknown;
};

export function getSuiteTestKey(testType: string, testEntityId: string) {
  return `${testType}:${testEntityId}`;
}

function getTableItemTestUrl(
  kind: TableItemKind,
  item: { id: TableItemId; table_id: TableId } | undefined,
  testId: DataTestId,
): string | undefined {
  return item === undefined
    ? undefined
    : Urls.dataTest(
        TABLE_ITEMS[kind].getPublishedItemUrl(item.table_id, item.id),
        testId,
      );
}

function findById<T extends { id: number }>(
  items: T[] | undefined,
  id: number,
): T | undefined {
  return items?.find((item) => item.id === id);
}

export function useSuiteTestCatalog(): SuiteTestCatalog {
  const transformTests = useListTransformTestsQuery({});
  const cardTests = useListCardTestsQuery({ "include-archived": true });
  const segmentTests = useListSegmentTestsQuery({ "include-archived": true });
  const actionTests = useListActionTestsQuery({ "include-archived": true });
  const measureTests = useListMeasureTestsQuery({ "include-archived": true });
  const segments = useListSegmentsQuery();
  const measures = useListMeasuresQuery();

  const queries = [
    transformTests,
    cardTests,
    segmentTests,
    actionTests,
    measureTests,
    segments,
    measures,
  ];
  const isLoading = queries.some((query) => query.isLoading);
  const error = queries.find((query) => query.error != null)?.error;

  const tests = useMemo<SuiteCatalogTest[]>(
    () => [
      ...(transformTests.data ?? []).map(
        (test): SuiteCatalogTest => ({
          testType: "transform",
          test,
          url: Urls.transformTest(test.transform_id, test.id),
        }),
      ),
      ...(cardTests.data ?? []).map(
        (test): SuiteCatalogTest => ({
          testType: "card",
          test,
          url: Urls.dataStudioMetricTest(test.card_id, test.id),
        }),
      ),
      ...(segmentTests.data ?? []).map(
        (test): SuiteCatalogTest => ({
          testType: "segment",
          test,
          url: getTableItemTestUrl(
            "segment",
            findById<Segment>(segments.data, test.segment_id),
            test.id,
          ),
        }),
      ),
      ...(actionTests.data ?? []).map(
        (test): SuiteCatalogTest => ({
          testType: "action",
          test,
          url: Urls.dataStudioActionTest(test.action_id, test.id),
        }),
      ),
      ...(measureTests.data ?? []).map(
        (test): SuiteCatalogTest => ({
          testType: "measure",
          test,
          url: getTableItemTestUrl(
            "measure",
            findById<Measure>(measures.data, test.measure_id),
            test.id,
          ),
        }),
      ),
    ],
    [
      transformTests.data,
      cardTests.data,
      segmentTests.data,
      actionTests.data,
      measureTests.data,
      segments.data,
      measures.data,
    ],
  );

  const byKey = useMemo(
    () =>
      new Map(
        tests.map((catalogTest) => [
          getSuiteTestKey(catalogTest.testType, catalogTest.test.entity_id),
          catalogTest,
        ]),
      ),
    [tests],
  );

  return useMemo(
    () => ({
      getTest: (testType: string, testEntityId: string) =>
        byKey.get(getSuiteTestKey(testType, testEntityId)),
      isLoading,
      error,
    }),
    [byKey, isLoading, error],
  );
}
