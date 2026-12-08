import type { ReactNode } from "react";

import { matchPath, toRouteObjects } from "metabase/router";
import * as Urls from "metabase/urls";

import {
  getActionTestRoutes,
  getDataModelMeasureTestRoutes,
  getDataModelSegmentTestRoutes,
  getMetricTestRoutes,
  getPublishedTableMeasureTestRoutes,
  getPublishedTableSegmentTestRoutes,
  getTransformTestRoutes,
} from "./routes";

function getMatchedRoutePaths(
  routes: ReactNode,
  parentPath: string,
  url: string,
) {
  return toRouteObjects(routes)
    .map((route) => route.path)
    .filter(
      (path) =>
        path !== undefined && matchPath(`${parentPath}/${path}`, url) !== null,
    );
}

describe("data test routes", () => {
  it.each([
    {
      description: "a transform test",
      routes: getTransformTestRoutes(),
      parentPath: "/data-studio/transforms",
      runUrl: Urls.dataTestRun(Urls.transformTest(1, 2), 7),
      routePath: ":transformId/tests/:testId/runs/:runId",
    },
    {
      description: "a metric test",
      routes: getMetricTestRoutes(),
      parentPath: "/data-studio/library/metrics",
      runUrl: Urls.dataTestRun(Urls.dataStudioMetricTest(1, 2), 7),
      routePath: ":cardId/tests/:testId/runs/:runId",
    },
    {
      description: "a segment test of a published table",
      routes: getPublishedTableSegmentTestRoutes(),
      parentPath: "/data-studio/library/tables",
      runUrl: Urls.dataTestRun(
        Urls.dataTest(Urls.dataStudioPublishedTableSegment(42, 3), 2),
        7,
      ),
      routePath: ":tableId/segments/:segmentId/tests/:testId/runs/:runId",
    },
    {
      description: "a segment test of a data model table",
      routes: getDataModelSegmentTestRoutes(),
      parentPath: "/data-studio/data",
      runUrl: Urls.dataTestRun(
        Urls.dataTest(
          Urls.dataStudioDataModelSegment({
            databaseId: 1,
            schemaName: "PUBLIC",
            tableId: 42,
            segmentId: 3,
          }),
          2,
        ),
        7,
      ),
      routePath:
        "database/:databaseId/schema/:schemaId/table/:tableId/segments/:segmentId/tests/:testId/runs/:runId",
    },
    {
      description: "a measure test of a published table",
      routes: getPublishedTableMeasureTestRoutes(),
      parentPath: "/data-studio/library/tables",
      runUrl: Urls.dataTestRun(
        Urls.dataTest(Urls.dataStudioPublishedTableMeasure(42, 3), 2),
        7,
      ),
      routePath: ":tableId/measures/:measureId/tests/:testId/runs/:runId",
    },
    {
      description: "a measure test of a data model table",
      routes: getDataModelMeasureTestRoutes(),
      parentPath: "/data-studio/data",
      runUrl: Urls.dataTestRun(
        Urls.dataTest(
          Urls.dataStudioDataModelMeasure({
            databaseId: 1,
            schemaName: "PUBLIC",
            tableId: 42,
            measureId: 3,
          }),
          2,
        ),
        7,
      ),
      routePath:
        "database/:databaseId/schema/:schemaId/table/:tableId/measures/:measureId/tests/:testId/runs/:runId",
    },
    {
      description: "an action test",
      routes: getActionTestRoutes(),
      parentPath: "/data-studio/actions",
      runUrl: Urls.dataTestRun(Urls.dataStudioActionTest(1, 2), 7),
      routePath: ":actionId/tests/:testId/runs/:runId",
    },
  ])(
    "has a page for the URL of a run of $description",
    ({ routes, parentPath, runUrl, routePath }) => {
      expect(getMatchedRoutePaths(routes, parentPath, runUrl)).toEqual([
        routePath,
      ]);
    },
  );
});
