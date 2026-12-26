import { lazyLoaders } from "__support__/lazy-routes";

import { getDataStudioTableRoutes } from "./routes";

describe("data studio table routes", () => {
  it("resolves every page", async () => {
    const loaders = lazyLoaders(getDataStudioTableRoutes());

    expect(loaders).toHaveLength(11);

    for (const load of loaders) {
      expect((await load()).Component).toBeDefined();
    }
  });
});
