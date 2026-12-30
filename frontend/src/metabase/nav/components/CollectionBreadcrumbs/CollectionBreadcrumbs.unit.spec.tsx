import userEvent from "@testing-library/user-event";
import { useState } from "react";

import {
  setupCollectionByIdEndpoint,
  setupGetDashboardEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import type { Collection, Dashboard, DashboardId } from "metabase-types/api";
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
  if (dashboard) {
    setupGetDashboardEndpoint(dashboard.id, dashboard);
  }

  return renderWithProviders(
    <CollectionBreadcrumbs
      collectionId={collection.id}
      dashboardId={dashboard?.id}
    />,
    { withRouter: true },
  );
}

function BreadcrumbsWithDashboardToggle() {
  const [dashboardId, setDashboardId] = useState<DashboardId | undefined>(
    DASHBOARD.id,
  );

  return (
    <>
      <CollectionBreadcrumbs
        collectionId={COLLECTION.id}
        dashboardId={dashboardId}
      />
      <button onClick={() => setDashboardId(undefined)}>Clear dashboard</button>
    </>
  );
}

describe("CollectionBreadcrumbs", () => {
  it("renders dashboard breadcrumbs after collection breadcrumbs (#76202)", async () => {
    setup({ dashboard: DASHBOARD });

    const collectionLink = await screen.findByRole("link", {
      name: /Foo Collection/,
    });
    const dashboardLink = await screen.findByRole("link", {
      name: /Bar Dashboard/,
    });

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

  it("removes the dashboard breadcrumb when its ID is cleared", async () => {
    setupCollectionByIdEndpoint({ collections: [COLLECTION] });
    setupGetDashboardEndpoint(DASHBOARD.id, DASHBOARD);
    renderWithProviders(<BreadcrumbsWithDashboardToggle />, {
      withRouter: true,
    });
    expect(
      await screen.findByRole("link", { name: /Bar Dashboard/ }),
    ).toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Clear dashboard" }),
    );

    expect(
      screen.queryByRole("link", { name: /Bar Dashboard/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: /Foo Collection/ }),
    ).toBeInTheDocument();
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
