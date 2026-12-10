import { useMemo } from "react";

import type { DataTestType } from "metabase-types/api";

import { getDataTestTypeDefinition } from "../test-types";
import type { DataTestByType, DataTestQueryResult } from "../types";

export type SuiteCatalogTestOf<K extends DataTestType> = {
  testType: K;
  test: DataTestByType[K];
  url: string | undefined;
};

export type SuiteCatalogTest = {
  [K in DataTestType]: SuiteCatalogTestOf<K>;
}[DataTestType];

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

function useCatalogTestsOfType<K extends DataTestType>(
  testType: K,
): DataTestQueryResult<SuiteCatalogTestOf<K>[]> {
  const definition = getDataTestTypeDefinition(testType);
  const tests = definition.useListAllTestsQuery();
  const testUrl = definition.useTestUrlOutsideSubject();
  const getTestUrl = testUrl.data;

  const catalogTests = useMemo(
    () =>
      tests.data === undefined || getTestUrl === undefined
        ? undefined
        : tests.data.map((test) => ({
            testType,
            test,
            url: getTestUrl(test),
          })),
    [testType, tests.data, getTestUrl],
  );

  return {
    data: catalogTests,
    isLoading: tests.isLoading || testUrl.isLoading,
    error: tests.error ?? testUrl.error,
  };
}

export function useSuiteTestCatalog(): SuiteTestCatalog {
  const testsByType: {
    [K in DataTestType]: DataTestQueryResult<SuiteCatalogTestOf<K>[]>;
  } = {
    transform: useCatalogTestsOfType("transform"),
    card: useCatalogTestsOfType("card"),
    segment: useCatalogTestsOfType("segment"),
    action: useCatalogTestsOfType("action"),
    measure: useCatalogTestsOfType("measure"),
  };
  const { transform, card, segment, action, measure } = testsByType;
  const results = [transform, card, segment, action, measure];
  const isLoading = results.some((result) => result.isLoading);
  const error = results.find((result) => result.error != null)?.error;

  const byKey = useMemo(
    () =>
      new Map(
        [
          ...(transform.data ?? []),
          ...(card.data ?? []),
          ...(segment.data ?? []),
          ...(action.data ?? []),
          ...(measure.data ?? []),
        ].map((catalogTest): [string, SuiteCatalogTest] => [
          getSuiteTestKey(catalogTest.testType, catalogTest.test.entity_id),
          catalogTest,
        ]),
      ),
    [transform.data, card.data, segment.data, action.data, measure.data],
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
