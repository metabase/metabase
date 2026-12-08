import type { ReactNode } from "react";

import { definePluginSlot } from "../slot";

export type DataTestingPlugin = {
  isEnabled: boolean;
  getTransformTestRoutes: () => ReactNode;
  getMetricTestRoutes: () => ReactNode;
  getPublishedTableSegmentTestRoutes: () => ReactNode;
  getDataModelSegmentTestRoutes: () => ReactNode;
  getActionTestRoutes: () => ReactNode;
  getDataStudioTestFixtureRoutes: () => ReactNode;
};

const getDefaultPluginDataTesting = (): DataTestingPlugin => ({
  isEnabled: false,
  getTransformTestRoutes: () => null,
  getMetricTestRoutes: () => null,
  getPublishedTableSegmentTestRoutes: () => null,
  getDataModelSegmentTestRoutes: () => null,
  getActionTestRoutes: () => null,
  getDataStudioTestFixtureRoutes: () => null,
});

export const PLUGIN_DATA_TESTING = definePluginSlot(
  getDefaultPluginDataTesting,
);
