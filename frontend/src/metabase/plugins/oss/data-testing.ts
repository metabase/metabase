import type { ReactNode } from "react";

import type { BaseEntityId, TransformTest } from "metabase-types/api";

import { definePluginSlot } from "../slot";

type TransformTestQueryResult = {
  data?: TransformTest;
  error?: unknown;
  isFetching: boolean;
};

type TransformTestRequest = {
  abort: () => void;
};

export type DataTestingPlugin = {
  isEnabled: boolean;
  getTransformTestRoutes: () => ReactNode;
  /** A lazy query hook, which returns a function that requests a transform test, and the state of that request. */
  useLazyGetTransformTestQuery: () => readonly [
    (entityId: BaseEntityId) => TransformTestRequest,
    TransformTestQueryResult,
    ...unknown[],
  ];
  getMetricTestRoutes: () => ReactNode;
  getPublishedTableSegmentTestRoutes: () => ReactNode;
  getDataModelSegmentTestRoutes: () => ReactNode;
  getActionTestRoutes: () => ReactNode;
  getPublishedTableMeasureTestRoutes: () => ReactNode;
  getDataModelMeasureTestRoutes: () => ReactNode;
  getTestSuiteRoutes: () => ReactNode;
  getDataStudioTestFixtureRoutes: () => ReactNode;
};

const getDefaultPluginDataTesting = (): DataTestingPlugin => ({
  isEnabled: false,
  getTransformTestRoutes: () => null,
  useLazyGetTransformTestQuery: () => [
    () => ({ abort: () => undefined }),
    { isFetching: false },
  ],
  getMetricTestRoutes: () => null,
  getPublishedTableSegmentTestRoutes: () => null,
  getDataModelSegmentTestRoutes: () => null,
  getActionTestRoutes: () => null,
  getPublishedTableMeasureTestRoutes: () => null,
  getDataModelMeasureTestRoutes: () => null,
  getTestSuiteRoutes: () => null,
  getDataStudioTestFixtureRoutes: () => null,
});

export const PLUGIN_DATA_TESTING = definePluginSlot(
  getDefaultPluginDataTesting,
);
