import { lazyLoaders } from "__support__/lazy-routes";

import { getServiceRoutes } from "./routes";

describe("routes of HTTP actions", () => {
  it("resolves every page of the services routes", async () => {
    const loaders = lazyLoaders(getServiceRoutes(() => null));

    expect(loaders).toHaveLength(6);

    for (const load of loaders) {
      expect((await load()).Component).toBeDefined();
    }
  });
});
