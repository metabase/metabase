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
  DownloadPermission,
  RawSeries,
  TokenFeatures,
} from "metabase-types/api";
import { DataPermissionValue } from "metabase-types/api";
import {
  createMockBookmark,
  createMockCollection,
  createMockDataset,
  createMockGroup,
  createMockHabitDatasetData,
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { createMockAnalysisCard } from "../../test-utils";

import { AnalysisActionsMenu } from "./AnalysisActionsMenu";

const EVENT_QUERY = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);

const EVENT_QUERY_WITHOUT_ACCESS = Lib.fromJsQuery(
  createMetadataProvider({ metadata: createMockMetadata({}) }),
  Lib.toJsQuery(EVENT_QUERY),
);

const ROOT_COLLECTION = createMockCollection({
  id: "root",
  name: "Our analytics",
});

const createResult = (
  card: Card | undefined,
  display: CardDisplayType = "bar",
  downloadPerms?: DownloadPermission,
): { rawSeries: RawSeries; dataset: Dataset } => {
  const dataset = createMockDataset({
    data: { ...createMockHabitDatasetData(), download_perms: downloadPerms },
  });
  return {
    rawSeries: [
      {
        card: {
          id: card?.id,
          name: "Weekly habit",
          display,
          visualization_settings: {},
          dataset_query: Lib.toJsQuery(EVENT_QUERY),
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
      eventQuery={EVENT_QUERY}
      canRevert
      onReverted={jest.fn()}
    />
  ) : null;
};

type SetupOpts = {
  card?: Card;
  isCardLoaded?: boolean;
  hasResult?: boolean;
  display?: CardDisplayType;
  downloadPerms?: DownloadPermission;
  eventQuery?: Lib.Query;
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
  downloadPerms,
  eventQuery = EVENT_QUERY,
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

  const result = hasResult
    ? createResult(card, display, downloadPerms)
    : undefined;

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
              eventQuery={eventQuery}
              canRevert
              onReverted={jest.fn()}
            />
          )
        }
      />
      <Route path="/product-analysis/:cardId" element={<div />} />
    </>,
    {
      storeInitialState: state,
      withRouter: true,
      withUndos: true,
      initialRoute: "/",
    },
  );
};

const openMenu = async () => {
  await userEvent.click(
    await screen.findByRole("button", { name: "More options" }),
  );
  return screen.findByRole("menu");
};

const openMenuOnceAlertsLoad = async () => {
  const menu = await openMenu();
  await within(menu).findByRole("menuitem", { name: /Create an alert/ });
  return menu;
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
      setup({ card: createMockAnalysisCard() });

      expect(getItemNames(await openMenuOnceAlertsLoad())).toEqual([
        "More info",
        "Add to dashboard",
        "Create an alert",
        "Bookmark",
        "Share",
        "Copy chart to clipboard",
        "Download results",
        "Move",
        "Duplicate",
        "Move to trash",
      ]);
    });

    it("downloads the card's result", async () => {
      const card = createMockAnalysisCard();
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
      setup({ card: createMockAnalysisCard({ dashboard_id: 3 }) });
      await openMenu();

      expect(
        screen.queryByRole("menuitem", { name: /Add to dashboard/ }),
      ).not.toBeInTheDocument();
    });

    it("can't be moved or put in the trash without write access", async () => {
      setup({ card: createMockAnalysisCard({ can_write: false }) });

      expect(getItemNames(await openMenuOnceAlertsLoad())).toEqual([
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
        card: createMockAnalysisCard(),
        eventQuery: EVENT_QUERY_WITHOUT_ACCESS,
      });
      await openMenu();

      expect(
        screen.queryByRole("menuitem", { name: /Duplicate/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Move$/ }),
      ).toBeInTheDocument();
    });

    it("keeps More info and the result items when it's in the trash", async () => {
      setup({ card: createMockAnalysisCard({ archived: true }) });

      expect(getItemNames(await openMenu())).toEqual([
        "More info",
        "Copy chart to clipboard",
        "Download results",
      ]);
    });

    it("opens the info sidesheet", async () => {
      setup({ card: createMockAnalysisCard() });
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
      const card = createMockAnalysisCard();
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
      const card = createMockAnalysisCard();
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
      setup({ card: createMockAnalysisCard() });
      await openMenu();

      await userEvent.click(
        screen.getByRole("menuitem", { name: /Move to trash/ }),
      );

      expect(
        await screen.findByRole("dialog", {
          name: "Move this analysis to trash?",
        }),
      ).toBeInTheDocument();
    });

    it("says the analysis was duplicated, and opens the copy as an analysis", async () => {
      setupCollectionsEndpoints({
        collections: [],
        rootCollection: ROOT_COLLECTION,
      });
      setupCollectionByIdEndpoint({ collections: [ROOT_COLLECTION] });
      setupCardCreateEndpoint();
      const { router } = setup({
        card: createMockAnalysisCard({ collection_id: null }),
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
      expect(screen.getByText("Analysis duplicated")).toBeInTheDocument();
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
      setup({ card: createMockAnalysisCard(), isPublicSharingEnabled: true });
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
        card: createMockAnalysisCard({ public_uuid: "abc" }),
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
        card: createMockAnalysisCard(),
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
      const card = createMockAnalysisCard();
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
      setup({ card: createMockAnalysisCard(), isAdmin: true });
      await openMenu();
      await openShareSubmenu();

      expect(
        screen.queryByRole("menuitem", { name: /public link/i }),
      ).not.toBeInTheDocument();
    });

    it("invites someone to view the analysis", async () => {
      const allUsers = createMockGroup({
        id: 1,
        name: "All Users",
        magic_group_type: "all-internal-users",
      });
      setupGroupsEndpoint([allUsers]);
      fetchMock.get("path:/api/permissions/invite-group-ids", [allUsers.id]);
      setup({ card: createMockAnalysisCard(), isAdmin: true });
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

      await userEvent.click(
        await screen.findByRole("combobox", { name: "Groups" }),
      );
      expect(
        await screen.findByText("Can view this analysis"),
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
        card: createMockAnalysisCard(),
        isAdmin: true,
        tokenFeatures: TOKEN_FEATURES,
      });

      expect(getItemNames(await openMenuOnceAlertsLoad())).toEqual([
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
        "Move to trash",
      ]);
    });

    it("disables copy and download for a user who can't download results", async () => {
      setup({
        downloadPerms: DataPermissionValue.NONE,
        tokenFeatures: { advanced_permissions: true },
      });
      await openMenu();

      expect(
        screen.getByRole("menuitem", { name: /Copy to clipboard/ }),
      ).toBeDisabled();
      expect(
        screen.getByRole("menuitem", { name: /Download results/ }),
      ).toBeDisabled();
    });

    it("hides caching, but not verification, from an admin without write access", async () => {
      setup({
        card: createMockAnalysisCard({ can_write: false }),
        isAdmin: true,
        tokenFeatures: TOKEN_FEATURES,
      });
      await openMenu();

      expect(
        screen.queryByRole("menuitem", { name: /Caching/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Verify this analysis/ }),
      ).toBeInTheDocument();
    });

    it("opens the caching settings of the analysis", async () => {
      setupPerformanceEndpoints([]);
      setup({ card: createMockAnalysisCard(), tokenFeatures: TOKEN_FEATURES });
      await openMenu();

      await userEvent.click(screen.getByRole("menuitem", { name: /Caching/ }));

      expect(
        await screen.findByRole("button", {
          name: /Clear cache for this analysis/,
        }),
      ).toBeInTheDocument();
    });
  });
});
