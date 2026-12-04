import { lazyLoaders } from "__support__/lazy-routes";

import { getDataStudioHttpActionRoutes } from "./routes";

describe("data studio HTTP action routes", () => {
  it("resolves every page", async () => {
    const loaders = lazyLoaders(getDataStudioHttpActionRoutes(() => null));

    expect(loaders).toHaveLength(7);

    for (const load of loaders) {
      expect((await load()).Component).toBeDefined();
    }
  });
});
