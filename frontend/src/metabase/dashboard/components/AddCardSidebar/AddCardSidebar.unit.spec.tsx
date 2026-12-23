import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCardQueryMetadataEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
} from "__support__/server-mocks";
import { createMockDashboardState, createMockState } from "__support__/state";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { getNextId } from "__support__/utils";
import { dashboardApi } from "metabase/api";
import { ROOT_COLLECTION as ROOT } from "metabase/common/collections/constants";
import { MockDashboardContext } from "metabase/dashboard/context/mock-context";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
// TODO: Move this to a more suitable location for sharing.
import type { Collection, CollectionItem, Dashboard } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockCollectionItem,
  createMockDashboard,
  createMockDataset,
  createMockSearchResult,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

import { AddCardSidebar } from "./AddCardSidebar";

const CURRENT_USER_ID = 1;
const PERSONAL_COLLECTION_ID = 100;

const COLLECTION = createMockCollection({
  id: 1,
  name: "Collection",
  can_write: true,
  is_personal: false,
  location: "/",
});

const SUBCOLLECTION = createMockCollection({
  id: 2,
  name: "Nested collection",
  can_write: true,
  is_personal: false,
  location: `/${COLLECTION.id}/`,
});

const PERSONAL_COLLECTION = createMockCollection({
  id: PERSONAL_COLLECTION_ID,
  name: "My personal collection",
  personal_owner_id: CURRENT_USER_ID,
  can_write: true,
  is_personal: true,
  location: "/",
});

const PERSONAL_SUBCOLLECTION = createMockCollection({
  id: PERSONAL_COLLECTION_ID + 1,
  name: "Nested personal collection",
  can_write: true,
  is_personal: true,
  location: `/${PERSONAL_COLLECTION.id}/`,
});

const ROOT_COLLECTION = createMockCollection({
  ...ROOT,
  can_write: true,
});

const COLLECTIONS = [
  ROOT_COLLECTION,
  COLLECTION,
  SUBCOLLECTION,
  PERSONAL_COLLECTION,
  PERSONAL_SUBCOLLECTION,
];

interface SetupOpts {
  collections: Collection[];
  collectionItems?: CollectionItem[];
  dashboard?: Dashboard;
  canCreateQueries?: boolean;
  canCreateNativeQueries?: boolean;
  collectionListGate?: Promise<void>;
}

async function setup({
  collections,
  collectionItems = [],
  dashboard = createMockDashboard({
    collection: ROOT_COLLECTION,
  }),
  canCreateQueries,
  canCreateNativeQueries,
  collectionListGate,
}: SetupOpts) {
  setupCollectionsEndpoints({
    collections,
  });
  if (collectionListGate) {
    const route = fetchMock.router.routes.find(
      ({ config }) => config.name === "collection-list",
    );
    const response = route?.config.response;
    if (typeof response !== "function") {
      throw new Error("Expected a collection-list response factory");
    }
    fetchMock.modifyRoute("collection-list", {
      response: async (call) => {
        await collectionListGate;
        return response(call);
      },
    });
  }
  setupCollectionItemsEndpoint({
    collection: createMockCollection(checkNotNull(dashboard.collection)),
    collectionItems,
  });

  const { store } = renderWithProviders(
    <MockDashboardContext
      dashboardId={dashboard.id}
      navigateToNewCardFromDashboard={null}
    >
      <AddCardSidebar />
    </MockDashboardContext>,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({
          id: CURRENT_USER_ID,
          personal_collection_id: PERSONAL_COLLECTION_ID,
          permissions: createMockUserPermissions({
            can_create_queries: canCreateQueries,
            can_create_native_queries: canCreateNativeQueries,
          }),
        }),
        dashboard: createMockDashboardState({
          dashboards: {
            [dashboard.id]: { ...dashboard, dashcards: [] },
          },
          dashboardId: dashboard.id,
        }),
      }),
    },
  );

  await waitFor(() => {
    expect(screen.queryByText("Loading...")).not.toBeInTheDocument();
  });

  return { store };
}

describe("AddCardSideBar", () => {
  it("should render no items", async () => {
    await setup({
      collections: [],
    });

    expect(screen.getByText("Nothing here")).toBeInTheDocument();
  });

  describe("dashboards in the root collection (public collection)", () => {
    const dashboardInRootCollection = createMockDashboard({
      collection: ROOT_COLLECTION,
    });

    it("should hide all personal collections", async () => {
      await setup({
        collections: COLLECTIONS,
        dashboard: dashboardInRootCollection,
      });

      assertBreadcrumbs([ROOT_COLLECTION]);

      expect(
        screen.getByRole("menuitem", {
          name: COLLECTION.name,
        }),
      ).toBeInTheDocument();

      expect(
        screen.queryByRole("menuitem", {
          name: PERSONAL_COLLECTION.name,
        }),
      ).not.toBeInTheDocument();
    });

    it("should show all questions", async () => {
      const collectionItems = [
        createMockCollectionItem({
          id: getNextId(),
          model: "card",
          name: "question 1",
        }),
        createMockCollectionItem({
          id: getNextId(),
          model: "card",
          name: "question 2",
        }),
      ];
      await setup({
        collections: COLLECTIONS,
        dashboard: dashboardInRootCollection,
        collectionItems,
      });

      assertBreadcrumbs([ROOT_COLLECTION]);

      collectionItems.forEach((collectionItem) => {
        expect(
          screen.getByRole("menuitem", {
            name: collectionItem.name,
          }),
        ).toBeInTheDocument();
      });
    });

    it("should search questions only in public collections", async () => {
      await setup({
        collections: COLLECTIONS,
        dashboard: dashboardInRootCollection,
      });

      const typedText = "dashboard";
      await userEvent.type(screen.getByPlaceholderText("Search…"), typedText);
      const baseQuery = {
        models: ["card", "dataset", "metric"],
        offset: 0,
        limit: 50,
      };
      const questionInPublicCollection = createMockSearchResult({
        name: "question in public collection",
        model: "card",
      });
      fetchMock.get({
        url: "path:/api/search",
        query: {
          ...baseQuery,
          q: typedText,
          filter_items_in_personal_collection: "exclude",
        },
        response: {
          data: [questionInPublicCollection],
        },
      });

      expect(
        await screen.findByText(questionInPublicCollection.name),
      ).toBeInTheDocument();
    });
  });

  it("should show personal collections after the dashboard is moved to a personal collection", async () => {
    const dashboard = createMockDashboard({ collection: ROOT_COLLECTION });
    const { store } = await setup({ collections: COLLECTIONS, dashboard });
    expect(
      screen.queryByRole("menuitem", { name: PERSONAL_COLLECTION.name }),
    ).not.toBeInTheDocument();

    fetchMock.put(`path:/api/dashboard/${dashboard.id}`, {
      ...dashboard,
      collection_id: PERSONAL_COLLECTION.id,
      collection: PERSONAL_COLLECTION,
    });
    await store.dispatch(
      dashboardApi.endpoints.updateDashboard.initiate({
        id: dashboard.id,
        collection_id: PERSONAL_COLLECTION.id,
      }),
    );

    expect(
      await screen.findByRole("menuitem", { name: PERSONAL_COLLECTION.name }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("menuitem", { name: COLLECTION.name }),
    ).toBeInTheDocument();
  });

  describe("dashboards in public collections", () => {
    const dashboardInPublicSubcollection = createMockDashboard({
      collection: SUBCOLLECTION,
    });

    it("should show all questions", async () => {
      const collectionItems = [
        createMockCollectionItem({
          id: getNextId(),
          model: "card",
          name: "question 1",
        }),
        createMockCollectionItem({
          id: getNextId(),
          model: "card",
          name: "question 2",
        }),
      ];
      await setup({
        collections: COLLECTIONS,
        dashboard: dashboardInPublicSubcollection,
        collectionItems,
      });

      assertBreadcrumbs([ROOT_COLLECTION, COLLECTION, SUBCOLLECTION]);

      collectionItems.forEach((collectionItem) => {
        expect(
          screen.getByRole("menuitem", {
            name: collectionItem.name,
          }),
        ).toBeInTheDocument();
      });
    });

    it("should search questions only in public collections", async () => {
      await setup({
        collections: COLLECTIONS,
        dashboard: dashboardInPublicSubcollection,
      });

      const typedText = "dashboard";
      await userEvent.type(screen.getByPlaceholderText("Search…"), typedText);
      const baseQuery = {
        models: ["card", "dataset", "metric"],
        offset: 0,
        limit: 50,
      };
      const questionInPublicCollection = createMockSearchResult({
        name: "question in public collection",
        model: "card",
      });
      fetchMock.get({
        url: "path:/api/search",
        query: {
          ...baseQuery,
          q: typedText,
          filter_items_in_personal_collection: "exclude",
        },
        response: {
          data: [questionInPublicCollection],
        },
      });

      expect(
        await screen.findByText(questionInPublicCollection.name),
      ).toBeInTheDocument();
    });
  });

  describe("dashboards in personal collections", () => {
    const dashboardInPersonalSubcollection = createMockDashboard({
      collection: PERSONAL_SUBCOLLECTION,
    });

    it("should show all collections", async () => {
      await setup({
        collections: COLLECTIONS,
        dashboard: dashboardInPersonalSubcollection,
      });

      assertBreadcrumbs([
        ROOT_COLLECTION,
        PERSONAL_COLLECTION,
        PERSONAL_SUBCOLLECTION,
      ]);

      expect(screen.getByText("Nothing here")).toBeInTheDocument();
    });

    it("should show personal collections next to public ones in the root collection", async () => {
      setupCollectionItemsEndpoint({
        collection: ROOT_COLLECTION,
        collectionItems: [],
      });
      await setup({
        collections: COLLECTIONS,
        dashboard: dashboardInPersonalSubcollection,
      });

      // The collection tree loads after the sidebar renders
      await userEvent.click(await screen.findByText(ROOT_COLLECTION.name));

      expect(
        await screen.findByRole("menuitem", { name: PERSONAL_COLLECTION.name }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: COLLECTION.name }),
      ).toBeInTheDocument();
    });

    it("should show all questions", async () => {
      const collectionItems = [
        createMockCollectionItem({
          id: getNextId(),
          model: "card",
          name: "private question 1",
        }),
        createMockCollectionItem({
          id: getNextId(),
          model: "card",
          name: "private question 2",
        }),
      ];
      await setup({
        collections: COLLECTIONS,
        dashboard: dashboardInPersonalSubcollection,
        collectionItems,
      });

      assertBreadcrumbs([
        ROOT_COLLECTION,
        PERSONAL_COLLECTION,
        PERSONAL_SUBCOLLECTION,
      ]);

      collectionItems.forEach((collectionItem) => {
        expect(
          screen.getByRole("menuitem", {
            name: collectionItem.name,
          }),
        ).toBeInTheDocument();
      });
    });

    it("should search all questions", async () => {
      await setup({
        collections: COLLECTIONS,
        dashboard: dashboardInPersonalSubcollection,
      });

      const typedText = "dashboard";
      await userEvent.type(screen.getByPlaceholderText("Search…"), typedText);
      const baseQuery = {
        models: ["card", "dataset", "metric"],
        offset: 0,
        limit: 50,
      };
      const questionInPublicCollection = createMockSearchResult({
        id: 1,
        name: "question in public collection",
        model: "card",
      });
      const questionInPersonalCollection = createMockSearchResult({
        id: 2,
        name: "question in personal collection",
        model: "card",
      });
      fetchMock.get({
        url: "path:/api/search",
        query: {
          ...baseQuery,
          q: typedText,
        },
        response: {
          data: [questionInPublicCollection, questionInPersonalCollection],
        },
      });

      expect(
        await screen.findByText(questionInPublicCollection.name),
      ).toBeInTheDocument();
      expect(
        screen.getByText(questionInPersonalCollection.name),
      ).toBeInTheDocument();

      // There's no way to math a URL that a query param is not present
      // with fetch-mock, so we have to assert it manually.
      const call = fetchMock.callHistory.lastCall("path:/api/search");
      const urlObject = new URL(checkNotNull(call?.request?.url));
      expect(urlObject.pathname).toEqual("/api/search");
      expect(
        urlObject.searchParams.get("filter_items_in_personal_collection"),
      ).toEqual(null);
    });
  });

  describe("new buttons", () => {
    it("displays the 'New Question' button if the user has data access", async () => {
      await setup({
        collections: COLLECTIONS,
        canCreateQueries: true,
      });
      expect(await screen.findByText("New Question")).toBeInTheDocument();
      expect(screen.queryByText("New SQL query")).not.toBeInTheDocument();
    });

    it("displays the 'New Question' and 'New SQL query' button if the user has native write access", async () => {
      await setup({
        collections: COLLECTIONS,
        canCreateQueries: true,
        canCreateNativeQueries: true,
      });
      expect(await screen.findByTestId("new-button-bar")).toBeInTheDocument();
      expect(await screen.findByText("New Question")).toBeInTheDocument();
      expect(await screen.findByText("New SQL query")).toBeInTheDocument();
    });

    it("does not display any buttons if the user has no access to either", async () => {
      await setup({
        collections: COLLECTIONS,
        canCreateQueries: false,
        canCreateNativeQueries: false,
      });
      expect(await screen.findByPlaceholderText(/Search/)).toBeInTheDocument();
      expect(screen.queryByText("New Question")).not.toBeInTheDocument();
      expect(screen.queryByText("New SQL query")).not.toBeInTheDocument();
    });
  });

  it("lets a user who cannot create queries browse to another collection and add a saved question (metabase#44937)", async () => {
    const card = createMockCard({ id: getNextId(), name: "Orders" });
    setupCardEndpoints(card);
    setupCardQueryEndpoints(card, createMockDataset());
    setupCardQueryMetadataEndpoint(card, createMockCardQueryMetadata());
    setupCollectionItemsEndpoint({
      collection: ROOT_COLLECTION,
      collectionItems: [
        createMockCollectionItem({
          id: card.id,
          model: "card",
          name: card.name,
        }),
      ],
    });
    const dashboard = createMockDashboard({
      collection: PERSONAL_SUBCOLLECTION,
    });

    const response = defer<void>();
    const pending = setup({
      collections: COLLECTIONS,
      dashboard,
      collectionItems: [],
      canCreateQueries: false,
      canCreateNativeQueries: false,
      collectionListGate: response.promise,
    });
    try {
      await pending;
      expect(await screen.findByText("Nothing here")).toBeInTheDocument();
      expect(screen.getByPlaceholderText(/Search/)).toBeInTheDocument();
      expect(screen.queryByTestId("new-button-bar")).not.toBeInTheDocument();
      expect(
        fetchMock.callHistory.calls("path:/api/collection", { method: "GET" }),
      ).toHaveLength(1);
      expect(screen.queryByText(ROOT_COLLECTION.name)).not.toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: card.name }),
      ).not.toBeInTheDocument();
    } finally {
      await act(async () => {
        response.resolve();
      });
    }
    const { store } = await pending;

    await userEvent.click(await screen.findByText(ROOT_COLLECTION.name));

    expect(
      await screen.findByRole("menuitem", { name: COLLECTION.name }),
    ).toBeInTheDocument();
    await userEvent.click(
      await screen.findByRole("menuitem", { name: card.name }),
    );

    await waitFor(() => {
      const { dashboards, dashcards } = store.getState().dashboard;
      const addedDashcards = dashboards[dashboard.id].dashcards.map(
        (dashcardId) => dashcards[dashcardId],
      );
      expect(addedDashcards).toEqual([
        expect.objectContaining({ card_id: card.id }),
      ]);
    });
  });
});

function assertBreadcrumbs(collections: Collection[]) {
  collections.forEach((collection) => {
    expect(screen.getByText(collection.name)).toBeInTheDocument();
  });
}
