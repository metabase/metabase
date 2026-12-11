import type { ReactNode } from "react";

import { matchPath, toRouteObjects } from "metabase/router";
import * as Urls from "metabase/urls";

import {
  DataModelMeasureTestListPage,
  PublishedTableMeasureTestListPage,
} from "./pages/MeasureTestListPage";
import { MeasureTestOverviewPage } from "./pages/MeasureTestOverviewPage";
import { MeasureTestRunPage } from "./pages/MeasureTestRunPage";
import { MeasureTestRunsPage } from "./pages/MeasureTestRunsPage";
import { NewTestFixturePage } from "./pages/NewTestFixturePage";
import {
  DataModelSegmentTestListPage,
  PublishedTableSegmentTestListPage,
} from "./pages/SegmentTestListPage";
import { SegmentTestOverviewPage } from "./pages/SegmentTestOverviewPage";
import { SegmentTestRunPage } from "./pages/SegmentTestRunPage";
import { SegmentTestRunsPage } from "./pages/SegmentTestRunsPage";
import { TestFixtureListPage } from "./pages/TestFixtureListPage";
import { TestFixturePage, TestFixtureTestsPage } from "./pages/TestFixturePage";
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

function getMatchedRoutes(routes: ReactNode, parentPath: string, url: string) {
  return toRouteObjects(routes).filter(
    (route) =>
      route.path !== undefined &&
      matchPath(`${parentPath}/${route.path}`, url) !== null,
  );
}

function getMatchedRoutePaths(
  routes: ReactNode,
  parentPath: string,
  url: string,
) {
  return getMatchedRoutes(routes, parentPath, url).map((route) => route.path);
}

const TEST_ID = 2;
const RUN_ID = 7;
const DATA_MODEL_TABLE = { databaseId: 1, schemaName: "PUBLIC", tableId: 42 };

const TABLE_ITEM_TEST_ROUTES = [
  {
    description: "segment tests of a published table",
    routes: getPublishedTableSegmentTestRoutes(),
    parentPath: "/data-studio/library/tables",
    itemUrl: Urls.dataStudioPublishedTableSegment(42, 3),
    listPage: PublishedTableSegmentTestListPage,
    overviewPage: SegmentTestOverviewPage,
    runsPage: SegmentTestRunsPage,
    runPage: SegmentTestRunPage,
  },
  {
    description: "segment tests of a data model table",
    routes: getDataModelSegmentTestRoutes(),
    parentPath: "/data-studio/data",
    itemUrl: Urls.dataStudioDataModelSegment({
      ...DATA_MODEL_TABLE,
      segmentId: 3,
    }),
    listPage: DataModelSegmentTestListPage,
    overviewPage: SegmentTestOverviewPage,
    runsPage: SegmentTestRunsPage,
    runPage: SegmentTestRunPage,
  },
  {
    description: "measure tests of a published table",
    routes: getPublishedTableMeasureTestRoutes(),
    parentPath: "/data-studio/library/tables",
    itemUrl: Urls.dataStudioPublishedTableMeasure(42, 3),
    listPage: PublishedTableMeasureTestListPage,
    overviewPage: MeasureTestOverviewPage,
    runsPage: MeasureTestRunsPage,
    runPage: MeasureTestRunPage,
  },
  {
    description: "measure tests of a data model table",
    routes: getDataModelMeasureTestRoutes(),
    parentPath: "/data-studio/data",
    itemUrl: Urls.dataStudioDataModelMeasure({
      ...DATA_MODEL_TABLE,
      measureId: 3,
    }),
    listPage: DataModelMeasureTestListPage,
    overviewPage: MeasureTestOverviewPage,
    runsPage: MeasureTestRunsPage,
    runPage: MeasureTestRunPage,
  },
].flatMap(
  ({
    description,
    routes,
    parentPath,
    itemUrl,
    listPage,
    overviewPage,
    runsPage,
    runPage,
  }) => {
    const testUrl = Urls.dataTest(itemUrl, TEST_ID);
    return [
      { page: "list", url: Urls.dataTestList(itemUrl), Page: listPage },
      { page: "overview", url: testUrl, Page: overviewPage },
      { page: "runs", url: Urls.dataTestRuns(testUrl), Page: runsPage },
      {
        page: "run",
        url: Urls.dataTestRun(testUrl, RUN_ID),
        Page: runPage,
      },
    ].map((route) => ({ ...route, description, routes, parentPath }));
  },
);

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
      description: "segment tests of a published table",
      routes: getPublishedTableSegmentTestRoutes(),
      parentPath: "/data-studio/library/tables",
      runUrl: Urls.dataTestRun(
        Urls.dataTest(Urls.dataStudioPublishedTableSegment(42, 3), 2),
        7,
      ),
      routePath: ":tableId/segments/:segmentId/tests/:testId/runs/:runId",
    },
    {
      description: "segment tests of a data model table",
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
      description: "measure tests of a published table",
      routes: getPublishedTableMeasureTestRoutes(),
      parentPath: "/data-studio/library/tables",
      runUrl: Urls.dataTestRun(
        Urls.dataTest(Urls.dataStudioPublishedTableMeasure(42, 3), 2),
        7,
      ),
      routePath: ":tableId/measures/:measureId/tests/:testId/runs/:runId",
    },
    {
      description: "measure tests of a data model table",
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

  it.each(TABLE_ITEM_TEST_ROUTES)(
    "loads the $page page for $description",
    async ({ routes, parentPath, url, Page }) => {
      const matchedRoutes = getMatchedRoutes(routes, parentPath, url);
      expect(matchedRoutes).toHaveLength(1);

      const [{ lazy }] = matchedRoutes;
      expect(typeof lazy === "function" ? await lazy() : undefined).toEqual({
        Component: Page,
      });
    },
  );
});

describe("test fixture routes", () => {
  const [fixturesRoute] = toRouteObjects(getDataStudioTestFixtureRoutes());
  const fixturePages = (fixturesRoute.children ?? []).map((route) => ({
    path: route.index ? "test-fixtures" : `test-fixtures/${route.path}`,
    lazy: route.lazy,
  }));

  function getFixturePagesForUrl(url: string) {
    return fixturePages.filter(
      ({ path }) => matchPath(`/data-studio/${path}`, url) !== null,
    );
  }

  it.each([
    { url: Urls.dataStudioTestFixtures(), path: "test-fixtures" },
    { url: Urls.dataStudioTestFixture(7), path: "test-fixtures/:fixtureId" },
    {
      url: Urls.dataStudioTestFixtureTests(7),
      path: "test-fixtures/:fixtureId/tests",
    },
  ])("has a page for $url", ({ url, path }) => {
    expect(getFixturePagesForUrl(url).map((page) => page.path)).toEqual([path]);
  });

  it("has a page for the new fixture URL", () => {
    expect(
      getFixturePagesForUrl(Urls.newDataStudioTestFixture()).map(
        (page) => page.path,
      ),
    ).toContain("test-fixtures/new");
  });

  it.each([
    { path: "test-fixtures", Page: TestFixtureListPage },
    { path: "test-fixtures/new", Page: NewTestFixturePage },
    { path: "test-fixtures/:fixtureId", Page: TestFixturePage },
    { path: "test-fixtures/:fixtureId/tests", Page: TestFixtureTestsPage },
  ])("loads $Page.name at $path", async ({ path, Page }) => {
    const page = fixturePages.find((fixturePage) => fixturePage.path === path);
    const lazy = page?.lazy;

    expect(typeof lazy === "function" ? await lazy() : undefined).toEqual({
      Component: Page,
    });
  });
});
