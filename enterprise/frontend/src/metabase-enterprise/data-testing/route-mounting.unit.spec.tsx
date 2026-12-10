import type { ReactNode } from "react";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { getDataStudioMetadataRoutes } from "metabase/data-studio/data-model/routes";
import { matchPath, toRouteObjects } from "metabase/router";
import { getDataStudioTableRoutes } from "metabase-enterprise/data-studio/library/tables/routes";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import {
  DataModelMeasureTestListPage,
  PublishedTableMeasureTestListPage,
} from "./pages/MeasureTestListPage";
import { MeasureTestRunPage } from "./pages/MeasureTestRunPage";
import { DataModelSegmentTestListPage } from "./pages/SegmentTestListPage";

type RouteObjects = ReturnType<typeof toRouteObjects>;

function getLeafRoutes(routes: RouteObjects, parentPath: string): RouteObjects {
  return routes.flatMap((route) => {
    const path =
      route.path === undefined ? parentPath : `${parentPath}/${route.path}`;
    return route.children
      ? getLeafRoutes(route.children, path)
      : [{ ...route, path }];
  });
}

async function loadedPage(tree: ReactNode, url: string) {
  const route = getLeafRoutes(toRouteObjects(tree), "").find(
    ({ path }) => path !== undefined && matchPath(path, url) !== null,
  );
  return typeof route?.lazy === "function" ? await route.lazy() : undefined;
}

describe("measure test routes are mounted in the Data Studio route trees", () => {
  beforeAll(() => {
    mockSettings({
      "token-features": createMockTokenFeatures({ "transforms-testing": true }),
    });
    setupEnterpriseOnlyPlugin("data-testing");
  });

  it("control: the data model tree loads the segment test list", async () => {
    expect(
      await loadedPage(
        getDataStudioMetadataRoutes(),
        "/database/1/schema/1:PUBLIC/table/42/segments/7/tests",
      ),
    ).toEqual({ Component: DataModelSegmentTestListPage });
  });

  it("the data model tree loads the measure test list", async () => {
    expect(
      await loadedPage(
        getDataStudioMetadataRoutes(),
        "/database/1/schema/1:PUBLIC/table/42/measures/7/tests",
      ),
    ).toEqual({ Component: DataModelMeasureTestListPage });
  });

  it("the data model tree loads a measure test run", async () => {
    expect(
      await loadedPage(
        getDataStudioMetadataRoutes(),
        "/database/1/schema/1:PUBLIC/table/42/measures/7/tests/2/runs/9",
      ),
    ).toEqual({ Component: MeasureTestRunPage });
  });

  it("the library table tree loads the measure test list", async () => {
    expect(
      await loadedPage(
        getDataStudioTableRoutes(),
        "/tables/42/measures/7/tests",
      ),
    ).toEqual({ Component: PublishedTableMeasureTestListPage });
  });
});
