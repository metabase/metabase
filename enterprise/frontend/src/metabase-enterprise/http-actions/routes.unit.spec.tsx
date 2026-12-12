import { lazyLoaders } from "__support__/lazy-routes";

import { getDataActionRoutes, getServiceRoutes } from "./routes";

describe("routes of HTTP actions", () => {
  it.each([
    { name: "Data actions", getRoutes: getDataActionRoutes, count: 1 },
    { name: "services", getRoutes: getServiceRoutes, count: 6 },
  ])(
    "resolves every page of the $name routes",
    async ({ getRoutes, count }) => {
      const loaders = lazyLoaders(getRoutes(() => null));

      expect(loaders).toHaveLength(count);

      for (const load of loaders) {
        expect((await load()).Component).toBeDefined();
      }
    },
  );
});
