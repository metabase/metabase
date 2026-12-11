import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupRootCollectionItemsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import type { OmniPickerItem } from "metabase/common/components/Pickers";
import { FormProvider } from "metabase/forms";
import type { CollectionId } from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { FormCollectionAndDashboardPicker } from "./FormCollectionAndDashboardPicker";

const rootCollection = createMockCollection(ROOT_COLLECTION);

const collection1 = createMockCollection({
  id: 11,
  name: "First Collection",
  here: ["card"],
  below: ["card"],
  location: "/",
  can_write: true,
});

const officialCollection = createMockCollection({
  id: 12,
  name: "Official Collection",
  location: "/",
  authority_level: "official",
  can_write: true,
});

const rootCollectionItems = [
  createMockCollectionItem({
    id: 11,
    model: "collection",
    name: collection1.name,
    here: ["collection"],
    below: ["collection", "card"],
    collection_id: null,
    can_write: true,
  }),
];

type SetupOpts = {
  models: OmniPickerItem["model"][];
  collectionId?: CollectionId;
  isRemoteSyncMarkOfficial?: boolean;
};

function setup({
  models,
  collectionId = "root",
  isRemoteSyncMarkOfficial = false,
}: SetupOpts) {
  process.env.OVERSCAN = "20";
  mockGetBoundingClientRect();
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ official_collections: true }),
    "git-sync-enabled": true,
    "git-sync-mark-official": isRemoteSyncMarkOfficial,
  });
  setupEnterpriseOnlyPlugin("official_collections");

  setupRecentViewsAndSelectionsEndpoints([], ["views", "selections"]);
  setupDatabasesEndpoints([]);
  setupCollectionsEndpoints({
    collections: [collection1],
    rootCollection,
  });
  setupCollectionByIdEndpoint({
    collections: [collection1, officialCollection],
  });
  setupRootCollectionItemsEndpoint({ rootCollectionItems });
  setupCollectionItemsEndpoint({
    collection: collection1,
    collectionItems: [],
  });
  fetchMock.get("path:/api/search", { data: [] });
  fetchMock.get("path:/api/user/recipients", { data: [] });

  renderWithProviders(
    <FormProvider
      initialValues={{ collection_id: collectionId, dashboard_id: undefined }}
      onSubmit={jest.fn()}
    >
      <FormCollectionAndDashboardPicker
        collectionIdFieldName="collection_id"
        dashboardIdFieldName="dashboard_id"
        title="Where do you want to save this?"
        collectionPickerModalProps={{ models }}
      />
    </FormProvider>,
    { storeInitialState: createMockState({ settings }) },
  );
}

describe("FormCollectionAndDashboardPicker", () => {
  it('should show "New dashboard" button when models include "dashboard"', async () => {
    setup({ models: ["collection", "dashboard"] });

    await userEvent.click(
      screen.getByTestId("dashboard-and-collection-picker-button"),
    );
    await waitForLoaderToBeRemoved();

    expect(
      await screen.findByRole("button", { name: /new dashboard/i }),
    ).toBeInTheDocument();
  });

  it('should not show "New dashboard" button when models do not include "dashboard"', async () => {
    setup({ models: ["collection"] });

    await userEvent.click(
      screen.getByTestId("dashboard-and-collection-picker-button"),
    );
    await waitForLoaderToBeRemoved();

    // Wait for picker content to load. Scope to the modal because the picker button
    // behind it also renders "Our analytics" once the root collection resolves.
    expect(
      await within(screen.getByTestId("entity-picker-modal")).findByText(
        "Our analytics",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /new dashboard/i }),
    ).not.toBeInTheDocument();
  });

  it("shows official icon while synced content is not official", async () => {
    setup({
      models: ["collection"],
      collectionId: officialCollection.id,
      isRemoteSyncMarkOfficial: false,
    });

    const pickerButton = screen.getByTestId(
      "dashboard-and-collection-picker-button",
    );
    expect(
      await within(pickerButton).findByText(officialCollection.name),
    ).toBeInTheDocument();
    expect(
      within(pickerButton).getByLabelText("official_collection icon"),
    ).toBeInTheDocument();
    expect(
      within(pickerButton).queryByLabelText("folder icon"),
    ).not.toBeInTheDocument();
  });

  it("shows folder icon while synced content is official", async () => {
    setup({
      models: ["collection"],
      collectionId: officialCollection.id,
      isRemoteSyncMarkOfficial: true,
    });

    const pickerButton = screen.getByTestId(
      "dashboard-and-collection-picker-button",
    );
    expect(
      await within(pickerButton).findByText(officialCollection.name),
    ).toBeInTheDocument();
    expect(
      within(pickerButton).getByLabelText("folder icon"),
    ).toBeInTheDocument();
    expect(
      within(pickerButton).queryByLabelText("official_collection icon"),
    ).not.toBeInTheDocument();
  });
});
