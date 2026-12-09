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
  tests: SuiteCatalogTest[];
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
  const { data, isLoading, isFetching, error } =
    definition.useListAllTestsQuery();

  const catalogTests = useMemo(
    () =>
      data?.map((test) => ({
        testType,
        test,
        url: definition.getTestUrlOutsideSubject(test),
      })),
    [testType, data, definition],
  );

  return { data: catalogTests, isLoading, isFetching, error };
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

  const tests = useMemo(
    (): SuiteCatalogTest[] => [
      ...(transform.data ?? []),
      ...(card.data ?? []),
      ...(segment.data ?? []),
      ...(action.data ?? []),
      ...(measure.data ?? []),
    ],
    [transform.data, card.data, segment.data, action.data, measure.data],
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
      tests,
      getTest: (testType: string, testEntityId: string) =>
        byKey.get(getSuiteTestKey(testType, testEntityId)),
      isLoading,
      error,
    }),
    [tests, byKey, isLoading, error],
  );
}
