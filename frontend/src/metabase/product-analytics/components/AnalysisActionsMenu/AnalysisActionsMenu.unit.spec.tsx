import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { createMockMetadata } from "__support__/metadata";
import {
  setupBookmarksEndpoints,
  setupCardCreateEndpoint,
  setupCardEndpoints,
  setupCardPublicLinkEndpoints,
  setupCardQueryDownloadEndpoint,
  setupCollectionByIdEndpoint,
  setupCollectionsEndpoints,
  setupCreateBookmarkEndpoint,
  setupDeleteBookmarkEndpoint,
  setupEntityRevisionsEndpoint,
  setupGroupsEndpoint,
  setupLastDownloadFormatEndpoints,
  setupPublicLinkRefusalEndpoint,
} from "__support__/server-mocks";
import { setupListNotificationEndpoints } from "__support__/server-mocks/notification";
import { setupPerformanceEndpoints } from "__support__/server-mocks/performance";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { useGetCardQuery } from "metabase/api";
import { Route } from "metabase/router";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type {
  Bookmark,
  Card,
  CardDisplayType,
  CardId,
  Dataset,
  RawSeries,
  TokenFeatures,
} from "metabase-types/api";
import {
  createMockBookmark,
  createMockCard,
  createMockCollection,
  createMockDataset,
  createMockHabitDatasetData,
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { AnalysisActionsMenu } from "./AnalysisActionsMenu";

const BASE_QUERY = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);

const BASE_QUERY_WITHOUT_ACCESS = Lib.fromJsQuery(
  createMetadataProvider({ metadata: createMockMetadata({}) }),
  Lib.toJsQuery(BASE_QUERY),
);

const ROOT_COLLECTION = createMockCollection({
  id: "root",
  name: "Our analytics",
});

const createAnalysisCard = (opts: Partial<Card> = {}) =>
  createMockCard({
    id: 7,
    name: "Weekly habit",
    type: "product-analysis",
    display: "bar",
    can_write: true,
    ...opts,
  });

const createResult = (
  card: Card | undefined,
  display: CardDisplayType = "bar",
): { rawSeries: RawSeries; dataset: Dataset } => {
  const dataset = createMockDataset({ data: createMockHabitDatasetData() });
  return {
    rawSeries: [
      {
        card: {
          id: card?.id,
          name: "Weekly habit",
          display,
          visualization_settings: {},
          dataset_query: Lib.toJsQuery(BASE_QUERY),
        },
        data: dataset.data,
      },
    ],
    dataset,
  };
};

const LoadedCardMenu = ({ id }: { id: CardId }) => {
  const { data: card } = useGetCardQuery({ id });
  return card !== undefined ? (
    <AnalysisActionsMenu
      savedCard={card}
      rawSeries={null}
      dataset={undefined}
      baseQuery={BASE_QUERY}
      onReverted={jest.fn()}
    />
  ) : null;
};

type SetupOpts = {
  card?: Card;
  isCardLoaded?: boolean;
  hasResult?: boolean;
  display?: CardDisplayType;
  baseQuery?: Lib.Query;
  isAdmin?: boolean;
  isPublicSharingEnabled?: boolean;
  bookmarks?: Bookmark[];
  tokenFeatures?: Partial<TokenFeatures>;
};

const setup = ({
  card,
  isCardLoaded = false,
  hasResult = true,
  display,
  baseQuery = BASE_QUERY,
  isAdmin = false,
  isPublicSharingEnabled = false,
  bookmarks = [],
  tokenFeatures,
}: SetupOpts = {}) => {
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: isAdmin }),
    entities: createMockEntitiesState({ databases: [createSampleDatabase()] }),
    settings: mockSettings(
      createMockSettings({
        "site-url": "http://metabase.test",
        "enable-public-sharing": isPublicSharingEnabled,
        "token-features": createMockTokenFeatures(tokenFeatures),
      }),
    ),
  });
  if (tokenFeatures !== undefined) {
    setupEnterprisePlugins();
  }

  setupBookmarksEndpoints(bookmarks);
  setupLastDownloadFormatEndpoints();
  if (card !== undefined) {
    setupListNotificationEndpoints({ card_id: card.id }, []);
    setupPublicLinkRefusalEndpoint({ model: "card", id: card.id });
    setupEntityRevisionsEndpoint("card", card.id, []);
  }

  const result = hasResult ? createResult(card, display) : undefined;

  return renderWithProviders(
    <>
      <Route
        path="/"
        element={
          card !== undefined && isCardLoaded ? (
            <LoadedCardMenu id={card.id} />
          ) : (
            <AnalysisActionsMenu
              savedCard={card}
              rawSeries={result?.rawSeries ?? null}
              dataset={result?.dataset}
              baseQuery={baseQuery}
              onReverted={jest.fn()}
            />
          )
        }
      />
      <Route path="/product-analysis/:cardId" element={<div />} />
    </>,
    { storeInitialState: state, withRouter: true, initialRoute: "/" },
  );
};

const openMenu = async () => {
  await userEvent.click(
    await screen.findByRole("button", { name: "More options" }),
  );
  return screen.findByRole("menu");
};

const getItemNames = (menu: HTMLElement) =>
  within(menu)
    .getAllByRole("menuitem")
    .map((item) => item.textContent);

const openShareSubmenu = async () => {
  await userEvent.click(screen.getByRole("menuitem", { name: /Share/ }));
  return screen.findByRole("menuitem", { name: /Copy link/ });
};

describe("AnalysisActionsMenu", () => {
  beforeEach(() => {
    jest.mocked(navigator.clipboard.writeText).mockClear();
  });

  describe("a new analysis", () => {
    it("only has the result items", async () => {
      setup();

      expect(getItemNames(await openMenu())).toEqual([
        "Copy chart to clipboard",
        "Download results",
      ]);
    });

    it("disables the result items without a result", async () => {
      setup({ hasResult: false });
      await openMenu();

      expect(
        screen.getByRole("menuitem", { name: /Copy to clipboard/ }),
      ).toBeDisabled();
      expect(
        screen.getByRole("menuitem", { name: /Download results/ }),
      ).toBeDisabled();
    });

    it("offers to copy the rows of a table", async () => {
      setup({ display: "table" });
      await openMenu();

      expect(
        screen.getByRole("menuitem", { name: /Copy results to clipboard/ }),
      ).toBeInTheDocument();
    });

    it("downloads the result of the query that ran", async () => {
      fetchMock.post("path:/api/dataset/csv", {});
      setup();
      await openMenu();

      await userEvent.click(
        screen.getByRole("menuitem", { name: /Download results/ }),
      );
      await userEvent.click(
        await screen.findByTestId("download-results-button"),
      );

      await waitFor(() =>
        expect(fetchMock.callHistory.called("path:/api/dataset/csv")).toBe(
          true,
        ),
      );
      expect(screen.queryByRole("menu")).not.toBeInTheDocument();
    });
  });

  describe("a saved analysis", () => {
    it("has the card items around the result items", async () => {
      setup({ card: createAnalysisCard() });

      expect(getItemNames(await openMenu())).toEqual([
        "More info",
        "Add to dashboard",
        "Create an alert",
        "Bookmark",
        "Share",
        "Copy chart to clipboard",
        "Download results",
        "Move",
        "Duplicate",
        "Put in trash",
      ]);
    });

    it("downloads the card's result", async () => {
      const card = createAnalysisCard();
      setupCardQueryDownloadEndpoint(card, "csv");
      setup({ card });
      await openMenu();

      await userEvent.click(
        screen.getByRole("menuitem", { name: /Download results/ }),
      );
      await userEvent.click(
        await screen.findByTestId("download-results-button"),
      );

      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(`path:/api/card/${card.id}/query/csv`),
        ).toBe(true),
      );
    });

    it("can't be added to a dashboard when it's saved in one", async () => {
      setup({ card: createAnalysisCard({ dashboard_id: 3 }) });
      await openMenu();

      expect(
        screen.queryByRole("menuitem", { name: /Add to dashboard/ }),
      ).not.toBeInTheDocument();
    });

    it("can't be moved or put in the trash without write access", async () => {
      setup({ card: createAnalysisCard({ can_write: false }) });

      expect(getItemNames(await openMenu())).toEqual([
        "More info",
        "Add to dashboard",
        "Create an alert",
        "Bookmark",
        "Share",
        "Copy chart to clipboard",
        "Download results",
        "Duplicate",
      ]);
    });

    it("can't be duplicated by a user who can't query the event table", async () => {
      setup({
        card: createAnalysisCard(),
        baseQuery: BASE_QUERY_WITHOUT_ACCESS,
      });
      await openMenu();

      expect(
        screen.queryByRole("menuitem", { name: /Duplicate/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Move/ }),
      ).toBeInTheDocument();
    });

    it("keeps More info and the result items when it's in the trash", async () => {
      setup({ card: createAnalysisCard({ archived: true }) });

      expect(getItemNames(await openMenu())).toEqual([
        "More info",
        "Copy chart to clipboard",
        "Download results",
      ]);
    });

    it("opens the info sidesheet", async () => {
      setup({ card: createAnalysisCard() });
      await openMenu();

      await userEvent.click(
        screen.getByRole("menuitem", { name: /More info/ }),
      );

      expect(
        await screen.findByRole("heading", { name: "Info" }),
      ).toBeInTheDocument();
      expect(await screen.findByText("History")).toBeInTheDocument();
    });

    it("bookmarks the card", async () => {
      const card = createAnalysisCard();
      setupCreateBookmarkEndpoint({ item_id: card.id, type: "card" });
      setup({ card });
      await openMenu();

      await userEvent.click(screen.getByRole("menuitem", { name: /Bookmark/ }));

      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(`path:/api/bookmark/card/${card.id}`, {
            method: "POST",
          }),
        ).toBe(true),
      );
    });

    it("removes the card's bookmark", async () => {
      const card = createAnalysisCard();
      setupDeleteBookmarkEndpoint({ item_id: card.id, type: "card" });
      setup({
        card,
        bookmarks: [createMockBookmark({ type: "card", item_id: card.id })],
      });
      await openMenu();

      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Remove from bookmarks/ }),
      );

      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(`path:/api/bookmark/card/${card.id}`, {
            method: "DELETE",
          }),
        ).toBe(true),
      );
    });

    it("asks before putting the analysis in the trash", async () => {
      setup({ card: createAnalysisCard() });
      await openMenu();

      await userEvent.click(
        screen.getByRole("menuitem", { name: /Put in trash/ }),
      );

      expect(
        await screen.findByRole("dialog", {
          name: "Move this analysis to trash?",
        }),
      ).toBeInTheDocument();
    });

    it("opens the copy as an analysis", async () => {
      setupCollectionsEndpoints({
        collections: [],
        rootCollection: ROOT_COLLECTION,
      });
      setupCollectionByIdEndpoint({ collections: [ROOT_COLLECTION] });
      setupCardCreateEndpoint();
      const { router } = setup({
        card: createAnalysisCard({ collection_id: null }),
      });
      await openMenu();

      await userEvent.click(
        screen.getByRole("menuitem", { name: /Duplicate/ }),
      );
      const dialog = await screen.findByRole("dialog");
      await userEvent.click(
        await within(dialog).findByRole("button", { name: "Duplicate" }),
      );

      await waitFor(() =>
        expect(router?.location.pathname).toMatch(/^\/product-analysis\/\d+$/),
      );
      const request = fetchMock.callHistory.lastCall("card-create")?.options;
      const body: unknown = JSON.parse(String(request?.body));
      expect(body).toMatchObject({
        name: "Weekly habit - Duplicate",
        type: "product-analysis",
      });
    });
  });

  describe("share", () => {
    it("lets anyone copy the link to the analysis page", async () => {
      setup({ card: createAnalysisCard() });
      await openMenu();

      await userEvent.click(await openShareSubmenu());

      expect(navigator.clipboard.writeText).toHaveBeenCalledWith(
        "http://metabase.test/product-analysis/7",
      );
      expect(
        screen.queryByRole("menuitem", { name: /Embed/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /Invite someone/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /public link/i }),
      ).not.toBeInTheDocument();
    });

    it("lets a user copy a public link that exists", async () => {
      setup({
        card: createAnalysisCard({ public_uuid: "abc" }),
        isPublicSharingEnabled: true,
      });
      await openMenu();
      await openShareSubmenu();

      expect(
        screen.getByRole("menuitem", { name: /Copy public link/ }),
      ).toBeInTheDocument();
    });

    it("lets an admin embed, invite and make a public link", async () => {
      setup({
        card: createAnalysisCard(),
        isAdmin: true,
        isPublicSharingEnabled: true,
      });
      await openMenu();
      await openShareSubmenu();

      expect(
        screen.getByRole("menuitem", { name: /Embed/ }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Invite someone to view this/ }),
      ).toBeInTheDocument();
      expect(
        await screen.findByRole("menuitem", { name: /Create a public link/ }),
      ).toBeInTheDocument();
    });

    it("refreshes the card when an admin makes a public link", async () => {
      const card = createAnalysisCard();
      setupCardEndpoints(card);
      setupCardPublicLinkEndpoints(card.id);
      setup({
        card,
        isCardLoaded: true,
        isAdmin: true,
        isPublicSharingEnabled: true,
      });
      await openMenu();
      await openShareSubmenu();

      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Create a public link/ }),
      );

      await waitFor(() =>
        expect(fetchMock.callHistory.calls(`card-${card.id}-get`)).toHaveLength(
          2,
        ),
      );
    });

    it("hides the public link from an admin when public sharing is off", async () => {
      setup({ card: createAnalysisCard(), isAdmin: true });
      await openMenu();
      await openShareSubmenu();

      expect(
        screen.queryByRole("menuitem", { name: /public link/i }),
      ).not.toBeInTheDocument();
    });

    it("invites someone to view the analysis", async () => {
      setupGroupsEndpoint([]);
      fetchMock.get("path:/api/permissions/invite-group-ids", []);
      setup({ card: createAnalysisCard(), isAdmin: true });
      await openMenu();
      await openShareSubmenu();

      await userEvent.click(
        screen.getByRole("menuitem", { name: /Invite someone to view this/ }),
      );

      expect(
        await screen.findByRole("dialog", {
          name: "Invite someone to view this analysis",
        }),
      ).toBeInTheDocument();
    });
  });

  describe("with enterprise features", () => {
    const TOKEN_FEATURES = {
      content_verification: true,
      cache_granular_controls: true,
    };

    it("lets an admin verify the analysis and set its caching", async () => {
      setup({
        card: createAnalysisCard(),
        isAdmin: true,
        tokenFeatures: TOKEN_FEATURES,
      });

      expect(getItemNames(await openMenu())).toEqual([
        "More info",
        "Add to dashboard",
        "Create an alert",
        "Bookmark",
        "Share",
        "Copy chart to clipboard",
        "Download results",
        "Verify this analysis",
        "Caching",
        "Move",
        "Duplicate",
        "Put in trash",
      ]);
    });

    it("hides caching without write access", async () => {
      setup({
        card: createAnalysisCard({ can_write: false }),
        tokenFeatures: TOKEN_FEATURES,
      });
      await openMenu();

      expect(
        screen.queryByRole("menuitem", { name: /Caching/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /Verify/ }),
      ).not.toBeInTheDocument();
    });

    it("opens the caching settings as a question's", async () => {
      setupPerformanceEndpoints([]);
      setup({ card: createAnalysisCard(), tokenFeatures: TOKEN_FEATURES });
      await openMenu();

      await userEvent.click(screen.getByRole("menuitem", { name: /Caching/ }));

      expect(
        await screen.findByRole("button", {
          name: /Clear cache for this question/,
        }),
      ).toBeInTheDocument();
    });
  });
});
