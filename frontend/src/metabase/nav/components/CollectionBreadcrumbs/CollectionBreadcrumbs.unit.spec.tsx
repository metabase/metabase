import userEvent from "@testing-library/user-event";

import { setupCollectionByIdEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { CollectionEssentials, Dashboard } from "metabase-types/api";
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
  dashboard?: Dashboard;
  onClick?: (collection: CollectionEssentials) => void;
};

function setup({ dashboard, onClick }: SetupOpts = {}) {
  setupCollectionByIdEndpoint({ collections: [COLLECTION] });

  return renderWithProviders(
    <Route
      path="*"
      element={
        <CollectionBreadcrumbs
          collectionId={COLLECTION.id}
          baseCollectionId={null}
          dashboard={dashboard}
          onClick={onClick}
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
      name: "Foo Collection",
    });
    const dashboardLink = screen.getByRole("link", { name: "Bar Dashboard" });

    expect(screen.getAllByRole("link")).toEqual([
      collectionLink,
      dashboardLink,
    ]);
  });

  it("renders the collection without a dashboard", async () => {
    setup();

    expect(
      await screen.findByRole("link", { name: "Foo Collection" }),
    ).toBeInTheDocument();
    expect(screen.queryByText("Bar Dashboard")).not.toBeInTheDocument();
  });

  it("passes the selected collection to the click callback", async () => {
    const onClick = jest.fn<void, [CollectionEssentials]>();
    setup({ onClick });

    await userEvent.click(await screen.findByText("Foo Collection"));

    expect(onClick).toHaveBeenCalledTimes(1);
    expect(onClick).toHaveBeenCalledWith(COLLECTION);
  });
});
