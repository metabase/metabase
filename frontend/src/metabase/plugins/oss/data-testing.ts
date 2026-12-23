import type { ReactNode } from "react";

import { definePluginSlot } from "../slot";

export type DataTestingPlugin = {
  isEnabled: boolean;
  getTransformTestRoutes: () => ReactNode;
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
