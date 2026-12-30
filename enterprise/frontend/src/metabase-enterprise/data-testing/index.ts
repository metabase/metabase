import { PLUGIN_DATA_TESTING } from "metabase/plugins";
import { useLazyGetTransformTestQuery } from "metabase-enterprise/api";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import {
  getActionTestRoutes,
  getDataModelMeasureTestRoutes,
  getDataModelSegmentTestRoutes,
  getDataStudioTestFixtureRoutes,
  getMetricTestRoutes,
  getPublishedTableMeasureTestRoutes,
  getPublishedTableSegmentTestRoutes,
  getTransformTestRoutes,
} from "./routes";
import { getTestSuiteRoutes } from "./suites/routes";

export function initializePlugin() {
  if (hasPremiumFeature("transforms-testing")) {
    PLUGIN_DATA_TESTING.isEnabled = true;
    PLUGIN_DATA_TESTING.getTransformTestRoutes = getTransformTestRoutes;
    PLUGIN_DATA_TESTING.useLazyGetTransformTestQuery =
      useLazyGetTransformTestQuery;
    PLUGIN_DATA_TESTING.getMetricTestRoutes = getMetricTestRoutes;
    PLUGIN_DATA_TESTING.getPublishedTableSegmentTestRoutes =
      getPublishedTableSegmentTestRoutes;
    PLUGIN_DATA_TESTING.getDataModelSegmentTestRoutes =
      getDataModelSegmentTestRoutes;
    PLUGIN_DATA_TESTING.getActionTestRoutes = getActionTestRoutes;
    PLUGIN_DATA_TESTING.getPublishedTableMeasureTestRoutes =
      getPublishedTableMeasureTestRoutes;
    PLUGIN_DATA_TESTING.getDataModelMeasureTestRoutes =
      getDataModelMeasureTestRoutes;
    PLUGIN_DATA_TESTING.getTestSuiteRoutes = getTestSuiteRoutes;
    PLUGIN_DATA_TESTING.getDataStudioTestFixtureRoutes =
      getDataStudioTestFixtureRoutes;
  }
}
