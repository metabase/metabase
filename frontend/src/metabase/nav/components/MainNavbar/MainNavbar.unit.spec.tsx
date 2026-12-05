import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionItemsByIdEndpoints,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupSettingEndpoint,
  setupStatefulBookmarksEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { bookmarkApi } from "metabase/api";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { Route } from "metabase/router";
import type {
  Bookmark,
  CollectionId,
  CollectionItem,
} from "metabase-types/api";
import {
  createMockBookmark,
  createMockCollection,
  createMockCollectionItem,
  createMockDatabase,
  createMockUser,
} from "metabase-types/api/mocks";

import { MainNavbar } from "./MainNavbar";
import type { NavbarTabId } from "./types";

const LIBRARY_COLLECTION = createMockCollectionItem({
  id: 90,
  name: "Library",
  model: "collection",
  type: "library",
  is_library_root: true,
  here: ["collection"],
});

const LIBRARY_DATA_COLLECTION = createMockCollectionItem({
  id: 91,
  name: "Data",
  model: "collection",
  type: "library-data",
  is_library_root: true,
  location: "/90/",
  here: [],
});

const REGULAR_COLLECTION = createMockCollectionItem({
  id: 10,
  name: "Regular collection",
  model: "collection",
  here: [],
});

const BOOKMARK = createMockBookmark({
  id: "card-1",
  item_id: 1,
  type: "card",
  name: "Bookmarked question",
});

type SetupOpts = {
  rootItems?: CollectionItem[];
  hasRootItemsError?: boolean;
  storedTabId?: NavbarTabId;
  bookmarks?: Bookmark[];
  bookmarksDelayMs?: number;
};

function setup({
  rootItems = [],
  hasRootItemsError = false,
  storedTabId,
  bookmarks = [],
  bookmarksDelayMs,
}: SetupOpts = {}) {
  if (hasRootItemsError) {
    fetchMock.get("path:/api/collection/root/items", 500);
  }
  setupCollectionsEndpoints({
    collections: [],
    rootCollection: createMockCollection(ROOT_COLLECTION),
  });
  setupDatabasesEndpoints([createMockDatabase()]);
  setupUpdateSettingEndpoint();
  setupSettingEndpoint({ settingKey: "version-info", settingValue: {} });
  if (bookmarksDelayMs != null) {
    fetchMock.get("path:/api/bookmark", bookmarks, {
      delay: bookmarksDelayMs,
    });
  } else {
    setupStatefulBookmarksEndpoints(bookmarks);
  }
  setupCollectionItemsByIdEndpoints((id: CollectionId) => {
    if (id === "root") {
      return rootItems;
    }
    if (id === LIBRARY_COLLECTION.id) {
      return [LIBRARY_DATA_COLLECTION];
    }
    return [];
  });

  return renderWithProviders(<Route path="/" element={<MainNavbar />} />, {
    storeInitialState: createMockState({
      currentUser: createMockUser({ id: 1 }),
      settings: mockSettings({ "selected-tab-in-nav": storedTabId ?? null }),
    }),
    withRouter: true,
    withDND: true,
    initialRoute: "/",
  });
}

describe("MainNavbar", () => {
  describe("tab selection", () => {
    it("should open stored tab whose data loads after other navbar data", async () => {
      setup({
        storedTabId: "bookmarks",
        bookmarks: [BOOKMARK],
        bookmarksDelayMs: 300,
      });

      const tabList = await screen.findByRole("tablist");
      expect(
        within(tabList).getByRole("tab", { name: "Bookmarks" }),
      ).toHaveAttribute("aria-selected", "true");
    });

    it("should stay on default tab when hidden stored tab becomes visible again", async () => {
      const { store } = setup({
        storedTabId: "bookmarks",
        bookmarks: [BOOKMARK],
      });

      expect(
        await screen.findByRole("tab", { name: "Bookmarks" }),
      ).toHaveAttribute("aria-selected", "true");
      await userEvent.click(
        screen.getByRole("button", { name: "Remove bookmark" }),
      );
      await waitFor(() =>
        expect(
          screen.queryByRole("tab", { name: "Bookmarks" }),
        ).not.toBeInTheDocument(),
      );
      expect(screen.getByRole("tab", { name: "Collections" })).toHaveAttribute(
        "aria-selected",
        "true",
      );

      await act(async () => {
        await store.dispatch(
          bookmarkApi.endpoints.createBookmark.initiate({
            id: 2,
            type: "card",
          }),
        );
      });
      expect(
        await screen.findByRole("tab", { name: "Bookmarks" }),
      ).toHaveAttribute("aria-selected", "false");
      expect(screen.getByRole("tab", { name: "Collections" })).toHaveAttribute(
        "aria-selected",
        "true",
      );
    });
  });

  describe("loading state", () => {
    it("should show error view when root collections fail to load", async () => {
      setup({ hasRootItemsError: true });

      expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    });
  });

  describe("data tab", () => {
    it("should not show library section without library feature", async () => {
      setup({ rootItems: [LIBRARY_COLLECTION, REGULAR_COLLECTION] });

      await userEvent.click(await screen.findByRole("tab", { name: "Data" }));
      const panel = screen.getByTestId("main-navbar-tab-panel");
      expect(await within(panel).findByText("Models")).toBeInTheDocument();
      await fetchMock.callHistory.flush(true);
      expect(
        within(panel).queryByTestId("main-navbar-library"),
      ).not.toBeInTheDocument();
    });
  });
});
