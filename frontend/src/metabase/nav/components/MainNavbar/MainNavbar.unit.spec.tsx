import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionItemsByIdEndpoints,
  setupCollectionItemsEndpointWithError,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupSettingEndpoint,
  setupStatefulBookmarksEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { Route } from "metabase/router";
import type { CollectionId, CollectionItem } from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockDatabase,
  createMockUser,
} from "metabase-types/api/mocks";

import { MainNavbar } from "./MainNavbar";

const LIBRARY_COLLECTION = createMockCollectionItem({
  id: 90,
  name: "Library",
  model: "collection",
  type: "library",
  is_library_root: true,
  here: ["collection"],
  below: ["table"],
});

const LIBRARY_DATA_COLLECTION = createMockCollectionItem({
  id: 91,
  name: "Data",
  model: "collection",
  type: "library-data",
  is_library_root: true,
  location: "/90/",
  here: ["table"],
});

const REGULAR_COLLECTION = createMockCollectionItem({
  id: 10,
  name: "Regular collection",
  model: "collection",
  here: [],
});

type SetupOpts = {
  rootItems?: CollectionItem[];
  hasRootItemsError?: boolean;
};

function setup({ rootItems = [], hasRootItemsError = false }: SetupOpts = {}) {
  if (hasRootItemsError) {
    setupCollectionItemsEndpointWithError({ collectionId: "root" });
  }
  setupCollectionsEndpoints({
    collections: [],
    rootCollection: createMockCollection(ROOT_COLLECTION),
  });
  setupDatabasesEndpoints([createMockDatabase()]);
  setupUpdateSettingEndpoint();
  setupSettingEndpoint({ settingKey: "version-info", settingValue: {} });
  setupStatefulBookmarksEndpoints([]);
  setupCollectionItemsByIdEndpoints((id: CollectionId, searchParams) => {
    if (id === "root") {
      return searchParams.get("include-library") === "true"
        ? rootItems
        : rootItems.filter((item) => item.type !== "library");
    }
    if (id === LIBRARY_COLLECTION.id) {
      return [LIBRARY_DATA_COLLECTION];
    }
    return [];
  });

  return renderWithProviders(<Route path="/" element={<MainNavbar />} />, {
    storeInitialState: createMockState({
      currentUser: createMockUser({ id: 1 }),
    }),
    withRouter: true,
    withDND: true,
    initialRoute: "/",
  });
}

describe("MainNavbar", () => {
  describe("error state", () => {
    it("should keep other sections and show warning when root collections fail to load", async () => {
      setup({ hasRootItemsError: true });

      expect(await screen.findByText("Home")).toBeInTheDocument();
      expect(screen.queryByText("An error occurred")).not.toBeInTheDocument();
      await userEvent.hover(
        within(
          screen.getByRole("section", { name: "Collections" }),
        ).getByLabelText("warning icon"),
      );
      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        "Something went wrong",
      );
    });
  });

  describe("library section", () => {
    it("should show library as regular collection without library feature", async () => {
      setup({ rootItems: [LIBRARY_COLLECTION, REGULAR_COLLECTION] });

      const collectionTree = await screen.findByRole("tree", {
        name: "collection-tree",
      });
      expect(
        await within(collectionTree).findByText(REGULAR_COLLECTION.name),
      ).toBeInTheDocument();
      expect(
        within(
          within(collectionTree).getByRole("treeitem", {
            name: LIBRARY_COLLECTION.name,
          }),
        ).getByLabelText("folder icon"),
      ).toBeInTheDocument();
      await fetchMock.callHistory.flush(true);
      expect(
        screen.queryByRole("section", { name: "Library" }),
      ).not.toBeInTheDocument();
    });
  });
});
