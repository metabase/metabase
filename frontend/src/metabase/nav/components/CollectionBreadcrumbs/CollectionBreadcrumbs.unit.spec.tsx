import { setupCollectionByIdEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { Collection, Dashboard } from "metabase-types/api";
import {
  createMockCollection,
  createMockDashboard,
} from "metabase-types/api/mocks";

import { CollectionBreadcrumbs } from "./CollectionBreadcrumbs";

const COLLECTION = createMockCollection({
  id: 3,
  name: "Foo Collection",
});

const DASHBOARD = createMockDashboard({
  id: 4,
  name: "Bar Dashboard",
  collection_id: 3,
});

type SetupOpts = {
  collection?: Collection;
  dashboard?: Dashboard;
};

function setup({ collection = COLLECTION, dashboard }: SetupOpts = {}) {
  setupCollectionByIdEndpoint({ collections: [collection] });

  return renderWithProviders(
    <Route
      path="*"
      element={
        <CollectionBreadcrumbs
          collectionId={collection.id}
          dashboard={dashboard}
        />
      }
    />,
    { withRouter: true },
  );
}

describe("CollectionBreadcrumbs", () => {
  it("renders dashboard breadcrumbs after collection breadcrumbs (#76202)", async () => {
    setup({ dashboard: DASHBOARD });

    const collectionLink = await screen.findByRole("link", {
      name: /Foo Collection/,
    });
    const dashboardLink = screen.getByRole("link", { name: /Bar Dashboard/ });

    expect(screen.getAllByRole("link")).toEqual([
      collectionLink,
      dashboardLink,
    ]);
  });

  it("renders the collection without a dashboard", async () => {
    setup();

    expect(
      await screen.findByRole("link", { name: /Foo Collection/ }),
    ).toBeInTheDocument();
    expect(screen.queryByText("Bar Dashboard")).not.toBeInTheDocument();
  });

  it("renders ancestor names from the supplied collection response", async () => {
    setup({
      collection: createMockCollection({
        ...COLLECTION,
        effective_ancestors: [{ id: 2, name: "Parent collection" }],
      }),
    });

    expect(
      await screen.findByRole("link", { name: /Parent collection/ }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: /Foo Collection/ }),
    ).toBeInTheDocument();
  });
});
