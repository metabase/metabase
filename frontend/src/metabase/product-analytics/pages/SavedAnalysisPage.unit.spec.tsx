import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import {
  findRequestBodies,
  setupAdhocQueryEndpoint,
  setupCardCreateEndpoint,
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupMostRecentlyViewedDashboard,
  setupRecentViewsAndSelectionsEndpoints,
  setupTablesEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { act, renderRoutes, screen, waitFor, within } from "__support__/ui";
import { Api } from "metabase/api";
import { idTag } from "metabase/api/tags";
import { toRouteObjects } from "metabase/router";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import type { Card } from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockColumn,
  createMockDatabase,
  createMockDataset,
  createMockField,
  createMockProductAnalysis,
  createMockTable,
  createMockUser,
} from "metabase-types/api/mocks";

import { getSavedSettings } from "../analysis-card";
import { getRoutes } from "../routes";
import { getHabitDrill, getHabitQuery } from "../test-utils";
import { encodeSettings } from "../url-state";
import {
  JUST_CREATED_STATE,
  isJustCreated,
} from "../use-add-to-dashboard-toast";

registerVisualizations();

const EVENT_TABLE = createMockTable({
  id: 1,
  db_id: 1,
  schema: "public",
  name: "events",
  display_name: "Events",
  entity_type: "entity/EventTable",
  event_settings: {
    "columns.timestamp": "created_at",
    "columns.person": "user_id",
  },
  fields: [
    createMockField({
      id: 11,
      table_id: 1,
      name: "created_at",
      display_name: "Created At",
      base_type: "type/DateTime",
      effective_type: "type/DateTime",
    }),
    createMockField({
      id: 12,
      table_id: 1,
      name: "user_id",
      display_name: "User ID",
      base_type: "type/Text",
      effective_type: "type/Text",
    }),
    createMockField({
      id: 13,
      table_id: 1,
      name: "device_id",
      display_name: "Device ID",
      base_type: "type/Text",
      effective_type: "type/Text",
    }),
  ],
});

const METADATA_PROVIDER = createMetadataProvider({
  databaseId: EVENT_TABLE.db_id,
  metadata: createMockMetadata({
    databases: [
      createMockDatabase({ id: EVENT_TABLE.db_id, tables: [EVENT_TABLE] }),
    ],
  }),
});

const TABLE_QUERY = Lib.createTestQuery(METADATA_PROVIDER, {
  stages: [{ source: { type: "table", id: EVENT_TABLE.id } }],
});

const getColumnKey = (columnName: string) =>
  Lib.columnUniqueKey(
    checkNotNull(
      Lib.returnedColumns(TABLE_QUERY, -1).find(
        (column) =>
          Lib.displayInfo(TABLE_QUERY, -1, column).name === columnName,
      ),
    ),
  );

const ANALYSIS = createMockProductAnalysis({
  base_query: Lib.toJsQuery(TABLE_QUERY),
  granularity: "week",
  "columns.person": getColumnKey("user_id"),
  "columns.timestamp": getColumnKey("created_at"),
});

const ROOT_COLLECTION = createMockCollection({ id: "root", name: "Root" });

const COLLECTION = createMockCollection({ id: 1, name: "Growth" });

const CARD = createMockCard({
  id: 7,
  collection_id: COLLECTION.id,
  name: "Weekly habit",
  type: "product-analysis",
  display: "bar",
  table_id: EVENT_TABLE.id,
  can_write: true,
  product_analysis: ANALYSIS,
});

/** A Habit chart's result. A drill's title reads its columns. */
const CHART_DATASET = createMockDataset({
  data: {
    cols: [
      createMockColumn({ name: "periods", base_type: "type/Integer" }),
      createMockColumn({ name: "people", base_type: "type/Integer" }),
    ],
  },
});

type SetupOpts = {
  card?: Card;
  initialRoute?: string;
};

const setup = ({
  card = CARD,
  initialRoute = `/product-analysis/${card.id}`,
}: SetupOpts = {}) => {
  setupTablesEndpoints([EVENT_TABLE]);
  setupCardEndpoints(card);
  setupCardQueryEndpoints(card, CHART_DATASET);
  setupAdhocQueryEndpoint(createMockDataset());
  // The save modal's collection picker.
  setupCollectionByIdEndpoint({ collections: [COLLECTION] });
  setupCollectionsEndpoints({
    collections: [COLLECTION],
    rootCollection: ROOT_COLLECTION,
  });
  setupRecentViewsAndSelectionsEndpoints([]);
  setupRecentViewsAndSelectionsEndpoints([], ["selections"]);
  // The add-to-dashboard picker.
  setupMostRecentlyViewedDashboard();
  setupCollectionItemsEndpoint({ collection: COLLECTION, collectionItems: [] });
  const { router, store } = renderRoutes(toRouteObjects(getRoutes()), {
    initialRoute,
    withUndos: true,
    storeInitialState: createMockState({ currentUser: createMockUser() }),
  });
  return { router: checkNotNull(router), store };
};

const getCardRuns = () =>
  fetchMock.callHistory.calls(`path:/api/card/${CARD.id}/query`);
const getQueryRuns = () => fetchMock.callHistory.calls("path:/api/dataset");
const getCardFetches = () => fetchMock.callHistory.calls(`card-${CARD.id}-get`);

const changeGranularity = async (from: string, to: string) => {
  await userEvent.click(
    await screen.findByRole("button", { name: `by ${from}` }),
  );
  await userEvent.click(await screen.findByRole("option", { name: to }));
};

describe("SavedAnalysisPage", () => {
  it("opens with the saved name and settings, and runs the card", async () => {
    const { router } = setup();

    expect(await screen.findByDisplayValue("Weekly habit")).toBeInTheDocument();
    expect(
      await screen.findByRole("button", { name: "by week" }),
    ).toBeInTheDocument();
    await waitFor(() => expect(getCardRuns()).toHaveLength(1));
    expect(getQueryRuns()).toHaveLength(0);
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    expect(router.location.hash).toBe("");
  });

  it("opens a card that isn't an analysis in the query builder", async () => {
    const { router } = setup({
      card: createMockCard({ id: 7, name: "Orders", type: "question" }),
    });

    await waitFor(() =>
      expect(router.location.pathname).toBe("/question/7-orders"),
    );
  });

  it("shows an error for an analysis card without its analysis", async () => {
    const { router } = setup({ card: { ...CARD, product_analysis: null } });

    expect(
      await screen.findByText("This analysis is missing its settings."),
    ).toBeInTheDocument();
    expect(router.location.pathname).toBe(`/product-analysis/${CARD.id}`);
  });

  it("runs the analysis itself once it changes, and replaces the card", async () => {
    const { router } = setup();
    await waitFor(() => expect(getCardRuns()).toHaveLength(1));

    await changeGranularity("week", "Day");

    await waitFor(() => expect(getQueryRuns()).toHaveLength(1));
    expect(router.location.hash).not.toBe("");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));
    expect(
      await screen.findByRole("heading", { name: "Save analysis" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("radio", {
        name: 'Replace original analysis, "Weekly habit"',
      }),
    ).toBeChecked();
    // The card the server has after the save, which the page refetches.
    fetchMock.modifyRoute(`card-${CARD.id}-get`, {
      response: {
        ...CARD,
        product_analysis: { ...ANALYSIS, granularity: "day" },
      },
    });
    await userEvent.click(screen.getByTestId("save-question-button"));

    await waitFor(async () =>
      expect(
        await findRequestBodies({
          method: "PUT",
          urlSuffix: `/api/card/${CARD.id}`,
        }),
      ).toEqual([
        expect.objectContaining({
          product_analysis: { ...ANALYSIS, granularity: "day" },
        }),
      ]),
    );
    expect(await screen.findByText("Saved")).toBeInTheDocument();
    expect(screen.queryByTestId("save-question-modal")).not.toBeInTheDocument();
    await waitFor(() => expect(router.location.hash).toBe(""));
    expect(screen.getByRole("button", { name: "by day" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    // The result on screen is already the saved card's.
    expect(getCardRuns()).toHaveLength(1);
    expect(getQueryRuns()).toHaveLength(1);
  });

  it("saves a copy with unsaved changes without asking to discard them", async () => {
    const { router } = setup();
    // The created card's id, as the create endpoint's mock gives it.
    const copy = { ...CARD, id: 1, name: "Weekly habit - Modified" };
    setupCardCreateEndpoint();
    setupCardEndpoints(copy);
    setupCardQueryEndpoints(copy, createMockDataset());
    await changeGranularity("week", "Day");

    await userEvent.click(screen.getByRole("button", { name: "Save" }));
    await userEvent.click(
      await screen.findByRole("radio", { name: "Save as new analysis" }),
    );
    await userEvent.click(screen.getByTestId("save-question-button"));

    await waitFor(() =>
      expect(router.location.pathname).toBe(`/product-analysis/${copy.id}`),
    );
    expect(screen.queryByText("Discard your changes?")).not.toBeInTheDocument();
  });

  it("shows a drill from the URL over the saved analysis, without unsaved changes", async () => {
    const drill = getHabitDrill(
      getHabitQuery(EVENT_TABLE, METADATA_PROVIDER),
      6,
    );
    const { router } = setup({
      initialRoute: `/product-analysis/${CARD.id}#${encodeSettings({
        ...getSavedSettings(ANALYSIS),
        drill,
      })}`,
    });

    const dialog = await screen.findByRole("dialog", {
      name: "People active in 6 weeks",
    });
    await waitFor(() => expect(getCardRuns()).toHaveLength(1));
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

    await userEvent.click(
      within(dialog).getByRole("button", { name: "Close" }),
    );
    await waitFor(() => expect(router.location.hash).toBe(""));
  });

  it("lets a viewer who can't edit the card save a copy, but not rename it", async () => {
    setup({ card: { ...CARD, can_write: false } });

    expect(
      await screen.findByRole("heading", { name: "Weekly habit" }),
    ).toBeInTheDocument();
    expect(screen.queryByDisplayValue("Weekly habit")).not.toBeInTheDocument();
    await changeGranularity("week", "Day");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(
      await screen.findByRole("heading", { name: "Save new analysis" }),
    ).toBeInTheDocument();
    expect(screen.queryByRole("radio")).not.toBeInTheDocument();
  });

  it("renames the card from its title, without running it again", async () => {
    setup();
    const title = await screen.findByDisplayValue("Weekly habit");
    await waitFor(() => expect(getCardRuns()).toHaveLength(1));
    fetchMock.modifyRoute(`card-${CARD.id}-get`, {
      response: { ...CARD, name: "Monthly habit" },
    });

    await userEvent.clear(title);
    await userEvent.type(title, "Monthly habit");
    await userEvent.tab();

    await waitFor(async () =>
      expect(
        await findRequestBodies({
          method: "PUT",
          urlSuffix: `/api/card/${CARD.id}`,
        }),
      ).toEqual([{ name: "Monthly habit" }]),
    );
    // The page refetches the renamed card.
    await waitFor(() => expect(getCardFetches()).toHaveLength(2));
    expect(screen.getByDisplayValue("Monthly habit")).toBeInTheDocument();
    expect(getCardRuns()).toHaveLength(1);
    expect(getQueryRuns()).toHaveLength(0);
  });

  it("goes back to the saved name when a rename fails", async () => {
    setup();
    fetchMock.modifyRoute(`card-${CARD.id}-put`, {
      response: { status: 500, body: { message: "Couldn't save" } },
    });
    const title = await screen.findByDisplayValue("Weekly habit");

    await userEvent.clear(title);
    await userEvent.type(title, "Monthly habit");
    await userEvent.tab();

    expect(await screen.findByText("Couldn't save")).toBeInTheDocument();
    expect(await screen.findByDisplayValue("Weekly habit")).toBeInTheDocument();
  });

  it("asks to discard unsaved changes when leaving", async () => {
    const { router } = setup();
    await changeGranularity("week", "Day");

    act(() => {
      router.navigate("/");
    });

    expect(
      await screen.findByText("Discard your changes?"),
    ).toBeInTheDocument();
    expect(router.location.pathname).toBe(`/product-analysis/${CARD.id}`);
  });

  it("takes the settings of a version restored elsewhere", async () => {
    const { router, store } = setup();
    expect(
      await screen.findByRole("button", { name: /Previous 90 days/ }),
    ).toBeInTheDocument();

    fetchMock.modifyRoute(`card-${CARD.id}-get`, {
      response: {
        ...CARD,
        product_analysis: { ...ANALYSIS, date_range: "past30days" },
      },
    });
    act(() => {
      store.dispatch(Api.util.invalidateTags([idTag("card", CARD.id)]));
    });

    expect(
      await screen.findByRole("button", { name: /Previous 30 days/ }),
    ).toBeInTheDocument();
    expect(router.location.hash).toBe("");
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    await waitFor(() => expect(getCardRuns()).toHaveLength(2));
    expect(getQueryRuns()).toHaveLength(0);
  });

  it("builds the analysis with the saved role columns, not the table's", async () => {
    setup({
      card: {
        ...CARD,
        product_analysis: {
          ...ANALYSIS,
          "columns.person": getColumnKey("device_id"),
        },
      },
    });
    await changeGranularity("week", "Day");

    await waitFor(() => expect(getQueryRuns()).toHaveLength(1));
    const [request] = await findRequestBodies({
      method: "POST",
      urlSuffix: "/api/dataset",
    });
    const query = Lib.fromJsQuery(
      METADATA_PROVIDER,
      // The request body is the JSON of the analysis's query.
      request as Parameters<typeof Lib.fromJsQuery>[1],
    );
    expect(
      Lib.breakouts(query, 0).map(
        (breakout) => Lib.displayInfo(query, 0, breakout).displayName,
      ),
    ).toEqual(["Device ID"]);
  });

  it("offers to add a new analysis to a dashboard, with its setup open", async () => {
    const { router } = setup({ initialRoute: "/" });

    act(() => {
      router.navigate(`/product-analysis/${CARD.id}`, {
        state: JUST_CREATED_STATE,
      });
    });

    expect(await screen.findByText("Saved")).toBeInTheDocument();
    expect(screen.getByText("Add this to a dashboard")).toBeInTheDocument();
    expect(
      await screen.findByRole("heading", { name: "Setup" }),
    ).toBeInTheDocument();
    await waitFor(() =>
      expect(isJustCreated(router.location.state)).toBe(false),
    );

    await userEvent.click(screen.getByText("Add this to a dashboard"));
    expect(
      await screen.findByRole("heading", {
        name: "Add this analysis to a dashboard",
      }),
    ).toBeInTheDocument();
  });
});
