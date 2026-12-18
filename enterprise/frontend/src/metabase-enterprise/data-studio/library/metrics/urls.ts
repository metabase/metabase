import type { MetricUrls } from "metabase/common/metrics/types";
import * as Urls from "metabase/urls";

export const dataStudioMetricUrls: MetricUrls = {
  about: Urls.dataStudioMetric,
  overview: Urls.dataStudioMetricOverview,
  query: Urls.dataStudioMetricQuery,
  dimensions: Urls.dataStudioMetricDimensions,
  dependencies: Urls.dataStudioMetricDependencies,
  metricTree: Urls.dataStudioMetricTree,
  hasDefinitionPrototypes: true,
  history: Urls.dataStudioMetricHistory,
  tests: Urls.dataStudioMetricTestList,
  database: (databaseId) => Urls.dataStudioData({ databaseId }),
  table: (_databaseId, tableId) => Urls.dataStudioTable(tableId),
};
