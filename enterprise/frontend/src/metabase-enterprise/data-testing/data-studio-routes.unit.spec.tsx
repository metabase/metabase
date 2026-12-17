import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { lazyLoaders } from "__support__/lazy-routes";
import { mockSettings } from "__support__/settings";
import { getDataStudioRoutes } from "metabase/data-studio/routes";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import { TestFixtureListPage } from "./pages/TestFixtureListPage";
import { TestFixturePage, TestFixtureTestsPage } from "./pages/TestFixturePage";

const Guard = () => null;

async function getDataStudioPageComponents() {
  const loaders = lazyLoaders(getDataStudioRoutes(Guard));
  return Promise.all(loaders.map(async (load) => (await load()).Component));
}

describe("Data Studio routes with the data-testing plugin", () => {
  it("mounts the test fixture pages", async () => {
    mockSettings({
      "token-features": createMockTokenFeatures({ "transforms-testing": true }),
    });
    setupEnterpriseOnlyPlugin("data-testing");

    expect(await getDataStudioPageComponents()).toEqual(
      expect.arrayContaining([
        TestFixtureListPage,
        TestFixturePage,
        TestFixtureTestsPage,
      ]),
    );
  });
});
