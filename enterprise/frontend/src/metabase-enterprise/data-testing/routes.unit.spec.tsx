import type { ReactNode } from "react";

import { lazyLoaders } from "__support__/lazy-routes";
import { matchPath, toRouteObjects } from "metabase/router";
import * as Urls from "metabase/urls";

import {
  getActionTestRoutes,
  getDataModelSegmentTestRoutes,
  getDataStudioTestFixtureRoutes,
  getMetricTestRoutes,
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
        Urls.dataStudioPublishedTableSegmentTest(42, 3, 2),
        7,
      ),
      routePath: ":tableId/segments/:segmentId/tests/:testId/runs/:runId",
    },
    {
      description: "a segment test of a data model table",
      routes: getDataModelSegmentTestRoutes(),
      parentPath: "/data-studio/data",
      runUrl: Urls.dataTestRun(
        Urls.dataStudioDataModelSegmentTest(
          { databaseId: 1, schemaName: "PUBLIC", tableId: 42, segmentId: 3 },
          2,
        ),
        7,
      ),
      routePath:
        "database/:databaseId/schema/:schemaId/table/:tableId/segments/:segmentId/tests/:testId/runs/:runId",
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

describe("test fixture routes", () => {
  const [fixturesRoute] = toRouteObjects(getDataStudioTestFixtureRoutes());
  const fixturePagePaths = (fixturesRoute.children ?? []).map((route) =>
    route.index ? "test-fixtures" : `test-fixtures/${route.path}`,
  );

  it.each([
    { url: Urls.dataStudioTestFixtures(), path: "test-fixtures" },
    { url: Urls.dataStudioTestFixture(7), path: "test-fixtures/:fixtureId" },
  ])("has a page for $url", ({ url, path }) => {
    expect(
      fixturePagePaths.filter(
        (pagePath) => matchPath(`/data-studio/${pagePath}`, url) !== null,
      ),
    ).toEqual([path]);
  });

  it("loads a component for every fixture page", async () => {
    const loaders = lazyLoaders(getDataStudioTestFixtureRoutes());
    expect(loaders).toHaveLength(2);
    const modules = await Promise.all(loaders.map((load) => load()));
    modules.forEach((module) => expect(module.Component).toBeDefined());
  });
});
