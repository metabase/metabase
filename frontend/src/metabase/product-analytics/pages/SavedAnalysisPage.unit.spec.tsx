import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { createMockMetadata } from "__support__/metadata";
import {
  findRequestBodies,
  setupAdhocQueryEndpoint,
  setupBookmarksEndpoints,
  setupCardCreateEndpoint,
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupDeleteCardEndpoint,
  setupEntityRevisionsEndpoint,
  setupMostRecentlyViewedDashboard,
  setupNativeDatasetEndpoint,
  setupNotFoundCardEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupRevertRevisionEndpoint,
  setupTableQueryMetadataForbiddenEndpoint,
  setupTablesEndpoints,
  setupUnauthorizedCardEndpoints,
} from "__support__/server-mocks";
import { setupListNotificationEndpoints } from "__support__/server-mocks/notification";
import type { MockResponse } from "__support__/server-mocks/types";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { act, renderRoutes, screen, waitFor, within } from "__support__/ui";
import { Api } from "metabase/api";
import { idTag } from "metabase/api/tags";
import { toRouteObjects } from "metabase/router";
import { color } from "metabase/ui/colors";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type { Card, Dataset, Table, TokenFeatures } from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockColumn,
  createMockDatabase,
  createMockDataset,
  createMockDatasetData,
  createMockField,
  createMockHabitDatasetData,
  createMockModerationReview,
  createMockRevision,
  createMockSettings,
  createMockTable,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";
import { PRODUCTS_ID } from "metabase-types/api/mocks/presets";

import { createNewAnalysis } from "../new-analysis";
import { getRoutes } from "../routes";
import {
  createJsHabitAnalysis,
  createLifecycleAnalysis,
  getColumnUniqueKey,
  getHabitDrill,
  getHabitQuery,
  getTableQuery,
} from "../test-utils";
import { decodeAnalysis, encodeAnalysis } from "../url-state";
import {
  JUST_CREATED_STATE,
  isJustCreated,
} from "../use-add-to-dashboard-toast";

registerVisualizations();

const EVENT_TABLE = createMockTable({
  id: 1,
  db_id: 1,
  db: createMockDatabase({ id: 1 }),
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

const PEOPLE_ID_FIELD = createMockField({
  id: 21,
  table_id: 2,
  name: "id",
  display_name: "ID",
  base_type: "type/Text",
  effective_type: "type/Text",
  semantic_type: "type/PK",
});

const PEOPLE_TABLE = createMockTable({
  id: 2,
  db_id: 1,
  schema: "public",
  name: "people",
  display_name: "People",
  fields: [PEOPLE_ID_FIELD],
});

/** The event table, with its person column linked to the people table. */
const EVENT_TABLE_WITH_PEOPLE: Table = {
  ...EVENT_TABLE,
  fields: EVENT_TABLE.fields?.map((field) =>
    field.name === "user_id"
      ? {
          ...field,
          semantic_type: "type/FK",
          fk_target_field_id: PEOPLE_ID_FIELD.id,
          target: PEOPLE_ID_FIELD,
        }
      : field,
  ),
};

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

/** The saved analysis, a weekly Habit analysis, with `changes`. */
const getAnalysis = (changes: LibAnalysis.AnalysisChanges = {}) =>
  createJsHabitAnalysis(EVENT_TABLE.id, METADATA_PROVIDER, {
    granularity: "week",
    ...changes,
  });

const ANALYSIS = getAnalysis();

const PAST_30_DAYS: LibAnalysis.AnalysisDateRange = {
  type: "relative",
  value: -30,
  unit: "day",
};

/** The settings of the analysis in the URL hash. */
const getHashAnalysisInfo = (hash: string) =>
  LibAnalysis.displayInfo(
    LibAnalysis.fromJsAnalysis(
      METADATA_PROVIDER,
      checkNotNull(decodeAnalysis(hash.replace(/^#/, ""))),
    ),
  );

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

/**
 * A result Habit's chart can draw, so the chart has display options. A drill's
 * title reads its columns.
 */
const HABIT_DATASET: Dataset = createMockDataset({
  data: createMockHabitDatasetData(),
});

type SetupOpts = {
  tables?: Table[];
  /** Whether the viewer can query the event table. */
  canQueryTable?: boolean;
  card?: Card;
  /** Why the card doesn't load, when it doesn't. */
  cardError?: "forbidden" | "not-found";
  dataset?: Dataset;
  cardRun?: Dataset | Promise<Dataset>;
  /** The result of the analysis's own run. By default, `dataset`. */
  adhocRun?: MockResponse<Dataset>;
  initialRoute?: string;
  tokenFeatures?: Partial<TokenFeatures>;
};

const setup = ({
  tables = [EVENT_TABLE],
  canQueryTable = true,
  card = CARD,
  cardError,
  dataset = createMockDataset(),
  cardRun = dataset,
  adhocRun = dataset,
  initialRoute = `/product-analysis/${card.id}`,
  tokenFeatures,
}: SetupOpts = {}) => {
  const state = createMockState({
    currentUser: createMockUser(),
    settings: mockSettings(
      createMockSettings({
        "token-features": createMockTokenFeatures(tokenFeatures),
      }),
    ),
  });
  if (tokenFeatures !== undefined) {
    setupEnterprisePlugins();
  }
  if (canQueryTable) {
    setupTablesEndpoints(tables);
  } else {
    setupTableQueryMetadataForbiddenEndpoint(EVENT_TABLE.id);
  }
  if (cardError === "forbidden") {
    setupUnauthorizedCardEndpoints(card);
  } else if (cardError === "not-found") {
    setupNotFoundCardEndpoints(card.id);
  } else {
    setupCardEndpoints(card);
  }
  setupCardQueryEndpoints(card, cardRun);
  setupAdhocQueryEndpoint(adhocRun);
  // A drill offers its query as SQL when the table's database is known.
  setupNativeDatasetEndpoint({ query: "SELECT 1", params: null });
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
    storeInitialState: state,
  });
  return { router: checkNotNull(router), store };
};

const getCardRuns = () =>
  fetchMock.callHistory.calls(`path:/api/card/${CARD.id}/query`);
const getQueryRuns = () => fetchMock.callHistory.calls("path:/api/dataset");
const getCardFetches = () => fetchMock.callHistory.calls(`card-${CARD.id}-get`);

const openDisplayPanel = async () => {
  const button = await screen.findByRole("button", {
    name: "Show display options",
  });
  await waitFor(() => expect(button).toBeEnabled());
  await userEvent.click(button);
  return screen.findByRole("region", { name: "Chart settings" });
};

const findShowValuesToggle = () =>
  screen.findByRole("switch", { name: "Show values on data points" });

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
    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();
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

  it("shows that the viewer can't see a card they can't read", async () => {
    setup({ cardError: "forbidden" });

    expect(
      await screen.findByText("Sorry, you don’t have permission to see that."),
    ).toBeInTheDocument();
  });

  it("shows that a card that doesn't exist can't be found", async () => {
    setup({ cardError: "not-found" });

    expect(
      await screen.findByText("We're a little lost..."),
    ).toBeInTheDocument();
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
        product_analysis: getAnalysis({ granularity: "day" }),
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
          product_analysis: getAnalysis({ granularity: "day" }),
        }),
      ]),
    );
    expect(await screen.findByText("Saved")).toBeInTheDocument();
    expect(screen.queryByTestId("save-question-modal")).not.toBeInTheDocument();
    await waitFor(() => expect(router.location.hash).toBe(""));
    expect(screen.getByRole("button", { name: "by day" })).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();
    // The result on screen is already the saved card's.
    expect(getCardRuns()).toHaveLength(1);
    expect(getQueryRuns()).toHaveLength(1);
  });

  it("opens with unsaved changes from the URL, running only the changed analysis", async () => {
    const hash = encodeAnalysis(getAnalysis({ granularity: "day" }));
    setup({ initialRoute: `/product-analysis/${CARD.id}#${hash}` });

    expect(
      await screen.findByRole("button", { name: "by day" }),
    ).toBeInTheDocument();
    await waitFor(() => expect(getQueryRuns()).toHaveLength(1));
    expect(getCardRuns()).toHaveLength(0);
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
      getHabitQuery(EVENT_TABLE.id, METADATA_PROVIDER),
      6,
    );
    const { router } = setup({
      dataset: HABIT_DATASET,
      initialRoute: `/product-analysis/${CARD.id}#${encodeAnalysis(getAnalysis({ drill }))}`,
    });

    const dialog = await screen.findByRole("dialog", {
      name: "People active in 6 weeks",
    });
    await waitFor(() => expect(getCardRuns()).toHaveLength(1));
    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();

    await userEvent.click(
      within(dialog).getByRole("button", { name: "Close" }),
    );
    await waitFor(() => expect(router.location.hash).toBe(""));
  });

  it("asks for a people table on the saved person column, not the table's", async () => {
    const analysisChanges = { "columns.person": getColumnKey("device_id") };
    const analysis = getAnalysis(analysisChanges);
    const drill = getHabitDrill(
      getHabitQuery(EVENT_TABLE.id, METADATA_PROVIDER),
      6,
    );
    setup({
      tables: [EVENT_TABLE_WITH_PEOPLE, PEOPLE_TABLE],
      card: { ...CARD, product_analysis: analysis },
      dataset: HABIT_DATASET,
      initialRoute: `/product-analysis/${CARD.id}#${encodeAnalysis(getAnalysis({ ...analysisChanges, drill }))}`,
    });

    const dialog = await screen.findByRole("dialog", {
      name: "People active in 6 weeks",
    });
    expect(
      await within(dialog).findByText(
        "Ask an admin to link a people table to see people's properties here.",
      ),
    ).toBeInTheDocument();
  });

  describe("display options", () => {
    it("keeps running the card for a display change, and saves it with the analysis", async () => {
      const { router } = setup({ dataset: HABIT_DATASET });
      await waitFor(() => expect(getCardRuns()).toHaveLength(1));

      await openDisplayPanel();
      await userEvent.click(await findShowValuesToggle());

      await waitFor(() => expect(router.location.hash).not.toBe(""));
      expect(await findShowValuesToggle()).toBeChecked();
      expect(getCardRuns()).toHaveLength(1);
      expect(getQueryRuns()).toHaveLength(0);

      const displaySettings = { "graph.show_values": true };
      const productAnalysis = getAnalysis({
        "display.settings": displaySettings,
      });
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      expect(
        await screen.findByRole("radio", {
          name: 'Replace original analysis, "Weekly habit"',
        }),
      ).toBeChecked();
      fetchMock.modifyRoute(`card-${CARD.id}-get`, {
        response: { ...CARD, product_analysis: productAnalysis },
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
            product_analysis: productAnalysis,
            // What a dashboard draws the card with.
            visualization_settings: expect.objectContaining({
              "graph.metrics": ["__mb_people"],
              ...displaySettings,
            }),
          }),
        ]),
      );
      await waitFor(() => expect(router.location.hash).toBe(""));
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
      expect(await findShowValuesToggle()).toBeChecked();
    });

    it("opens with the saved display changes and colors", async () => {
      setup({
        dataset: HABIT_DATASET,
        card: {
          ...CARD,
          product_analysis: getAnalysis({
            "display.settings": { "graph.show_values": true },
            "display.colors": { series: "accent3" },
          }),
        },
      });

      const panel = await openDisplayPanel();

      expect(await findShowValuesToggle()).toBeChecked();
      expect(
        within(panel).getByLabelText(color("accent3")),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });

    it("saves a picked color with the analysis", async () => {
      const { router } = setup({ dataset: HABIT_DATASET });
      const panel = await openDisplayPanel();

      await userEvent.click(within(panel).getByLabelText(color("accent0")));
      await userEvent.click(
        within(await screen.findByRole("dialog")).getByLabelText(
          color("accent1"),
        ),
      );

      expect(
        await within(panel).findByLabelText(color("accent1")),
      ).toBeInTheDocument();
      expect(getHashAnalysisInfo(router.location.hash)).toMatchObject({
        "display.colors": { series: "accent1" },
      });
      expect(getQueryRuns()).toHaveLength(0);
      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
    });

    it("keeps the display changes, and the last result's chart and options, while the analysis reruns", async () => {
      const rerun = defer<Dataset>();
      const { router } = setup({
        dataset: HABIT_DATASET,
        adhocRun: () => rerun.promise,
      });
      await openDisplayPanel();
      await userEvent.click(await findShowValuesToggle());
      await waitFor(() => expect(router.location.hash).not.toBe(""));

      await changeGranularity("week", "Day");

      await waitFor(() => expect(getQueryRuns()).toHaveLength(1));
      expect(await screen.findByText("Doing science...")).toBeInTheDocument();
      expect(screen.getByTestId("visualization-root")).toBeInTheDocument();
      expect(await findShowValuesToggle()).toBeChecked();
      expect(
        screen.queryByText(
          "Display options appear once the chart has results.",
        ),
      ).not.toBeInTheDocument();

      rerun.resolve(HABIT_DATASET);

      await waitFor(() =>
        expect(screen.queryByText("Doing science...")).not.toBeInTheDocument(),
      );
      expect(await findShowValuesToggle()).toBeChecked();
      expect(getHashAnalysisInfo(router.location.hash)).toMatchObject({
        granularity: "day",
        "display.settings": { "graph.show_values": true },
      });
    });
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
        product_analysis: getAnalysis({ date_range: PAST_30_DAYS }),
      },
    });
    act(() => {
      store.dispatch(Api.util.invalidateTags([idTag("card", CARD.id)]));
    });

    expect(
      await screen.findByRole("button", { name: /Previous 30 days/ }),
    ).toBeInTheDocument();
    expect(router.location.hash).toBe("");
    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();
    await waitFor(() => expect(getCardRuns()).toHaveLength(2));
    expect(getQueryRuns()).toHaveLength(0);
  });

  it("drops unsaved changes once the card of a version restored from More info arrives", async () => {
    const created = createMockRevision({ id: 1 });
    const changed = createMockRevision({ id: 2, is_creation: false });
    setupEntityRevisionsEndpoint("card", CARD.id, [changed, created]);
    setupRevertRevisionEndpoint(created);
    setupBookmarksEndpoints([]);
    setupListNotificationEndpoints({ card_id: CARD.id }, []);
    const cardRun = defer<Dataset>();
    const { router } = setup({ cardRun: cardRun.promise });
    await changeGranularity("week", "Day");
    expect(router.location.hash).not.toBe("");
    fetchMock.modifyRoute(`card-${CARD.id}-get`, {
      response: {
        ...CARD,
        product_analysis: getAnalysis({ date_range: PAST_30_DAYS }),
      },
    });

    await userEvent.click(screen.getByRole("button", { name: "More options" }));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /More info/ }),
    );
    await userEvent.click(await screen.findByTestId("question-revert-button"));

    expect(
      await screen.findByRole("button", { name: /Previous 30 days/ }),
    ).toBeInTheDocument();
    await waitFor(() => expect(router.location.hash).toBe(""));
    expect(screen.getByRole("button", { name: "by week" })).toBeInTheDocument();
    await waitFor(() => expect(getCardRuns()).toHaveLength(2));
    expect(screen.getByText("Doing science...")).toBeInTheDocument();

    cardRun.resolve(HABIT_DATASET);

    await waitFor(() =>
      expect(screen.queryByText("Doing science...")).not.toBeInTheDocument(),
    );
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.queryByText("Discard your changes?")).not.toBeInTheDocument();
  });

  it("says that the database can't run a saved Cohorts analysis, and builds nothing", async () => {
    setup({
      tables: [
        {
          ...EVENT_TABLE,
          db: createMockDatabase({ id: EVENT_TABLE.db_id, features: [] }),
        },
      ],
      card: {
        ...CARD,
        display: "cohort",
        product_analysis: LibAnalysis.toJsAnalysis(
          createNewAnalysis("cohorts", EVENT_TABLE.id, METADATA_PROVIDER),
        ),
      },
    });

    expect(
      await screen.findByRole("heading", {
        name: "This table's database doesn't support this kind of analysis.",
      }),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Pick a table from another database."),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("heading", { name: "Do people keep coming back?" }),
    ).not.toBeInTheDocument();
    expect(getQueryRuns()).toHaveLength(0);
  });

  describe("view-only", () => {
    // A display the analysis itself never draws, so the chart can only be
    // drawn with the card's own display.
    const VIEW_ONLY_CARD: Card = { ...CARD, display: "scalar" };
    const VIEW_ONLY_DATASET = createMockDataset({
      data: createMockDatasetData({
        cols: [
          createMockColumn({ name: "__mb_people", base_type: "type/Integer" }),
        ],
        rows: [[123]],
      }),
    });

    it("shows the card's result to a viewer who can't query the event table, without anything that changes the analysis", async () => {
      setup({
        canQueryTable: false,
        card: VIEW_ONLY_CARD,
        dataset: VIEW_ONLY_DATASET,
      });

      expect(await screen.findByText("123")).toBeInTheDocument();
      expect(screen.getByText("View-only")).toBeInTheDocument();
      expect(screen.getByDisplayValue("Weekly habit")).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "More options" }),
      ).toBeInTheDocument();
      expect(getCardRuns()).toHaveLength(1);
      expect(getQueryRuns()).toHaveLength(0);
      expect(
        screen.queryByText("You don't have permissions to do that."),
      ).not.toBeInTheDocument();
      for (const name of [
        "Save",
        "Setup",
        "Event segments",
        "by week",
        "Show display options",
      ]) {
        expect(screen.queryByRole("button", { name })).not.toBeInTheDocument();
      }
    });

    it("shows an analysis on an event table an admin hid, and says why", async () => {
      setup({
        tables: [{ ...EVENT_TABLE, data_layer: "hidden" }],
        card: VIEW_ONLY_CARD,
        dataset: VIEW_ONLY_DATASET,
      });

      expect(await screen.findByText("123")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Setup" }),
      ).not.toBeInTheDocument();
      await userEvent.hover(screen.getByText("View-only"));
      expect(
        await screen.findByText(
          "One of the administrators hid the source table “Events”, making this analysis view-only.",
        ),
      ).toBeInTheDocument();
      expect(getCardRuns()).toHaveLength(1);
      expect(getQueryRuns()).toHaveLength(0);
    });

    it("shows the history without a way to restore a version", async () => {
      setupEntityRevisionsEndpoint("card", CARD.id, [
        createMockRevision({ id: 2, is_creation: false }),
        createMockRevision({ id: 1 }),
      ]);
      setupBookmarksEndpoints([]);
      setupListNotificationEndpoints({ card_id: CARD.id }, []);
      setup({
        canQueryTable: false,
        card: VIEW_ONLY_CARD,
        dataset: VIEW_ONLY_DATASET,
      });
      expect(await screen.findByText("View-only")).toBeInTheDocument();

      await userEvent.click(
        screen.getByRole("button", { name: "More options" }),
      );
      await userEvent.click(
        await screen.findByRole("menuitem", { name: /More info/ }),
      );

      const history = await screen.findByTestId("analysis-history-list");
      expect(
        within(history).getAllByTestId("revision-history-event"),
      ).toHaveLength(2);
      expect(
        within(history).queryByTestId("question-revert-button"),
      ).not.toBeInTheDocument();
    });

    it("runs the card, not the changes in the URL, and leaves without asking", async () => {
      const { router } = setup({
        canQueryTable: false,
        card: VIEW_ONLY_CARD,
        dataset: VIEW_ONLY_DATASET,
        initialRoute: `/product-analysis/${CARD.id}#${encodeAnalysis(getAnalysis({ granularity: "day" }))}`,
      });

      expect(await screen.findByText("123")).toBeInTheDocument();
      expect(getCardRuns()).toHaveLength(1);
      expect(getQueryRuns()).toHaveLength(0);

      act(() => {
        router.navigate("/");
      });

      await waitFor(() => expect(router.location.pathname).toBe("/"));
      expect(
        screen.queryByText("Discard your changes?"),
      ).not.toBeInTheDocument();
    });
  });

  describe("in the trash", () => {
    const TRASHED_CARD: Card = {
      ...CARD,
      archived: true,
      can_restore: true,
      can_delete: true,
    };

    it("shows no trash banner over an analysis that isn't trashed", async () => {
      setup();

      expect(
        await screen.findByRole("button", { name: "by week" }),
      ).toBeInTheDocument();
      expect(screen.queryByTestId("archive-banner")).not.toBeInTheDocument();
    });

    it("shows the trash banner over a trashed analysis", async () => {
      setup({ card: TRASHED_CARD });

      expect(
        await screen.findByText("This analysis is in the trash."),
      ).toBeInTheDocument();
    });

    it("deletes the analysis without asking to discard unsaved changes", async () => {
      setupDeleteCardEndpoint(CARD.id);
      const { router } = setup({ card: TRASHED_CARD });
      await changeGranularity("week", "Day");
      const banner = await screen.findByTestId("archive-banner");

      await userEvent.click(within(banner).getByText("Delete permanently"));
      await userEvent.click(
        await screen.findByRole("button", { name: "Delete permanently" }),
      );

      await waitFor(() => expect(router.location.pathname).toBe("/trash"));
      expect(
        screen.queryByText("Discard your changes?"),
      ).not.toBeInTheDocument();
    });
  });

  it("builds the analysis with the saved role columns, not the table's", async () => {
    setup({
      card: {
        ...CARD,
        product_analysis: getAnalysis({
          "columns.person": getColumnKey("device_id"),
        }),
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

  it("doesn't warn when the analysis uses the table's role columns", async () => {
    setup();

    expect(
      await screen.findByRole("button", { name: "by week" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("img", {
        name: "The event settings for Events have changed",
      }),
    ).not.toBeInTheDocument();
  });

  it("warns when the table's role columns have changed, and updates to them until undone", async () => {
    const { router } = setup({
      card: {
        ...CARD,
        product_analysis: getAnalysis({
          "columns.person": getColumnKey("device_id"),
        }),
      },
    });

    expect(
      await screen.findByRole("img", {
        name: "The event settings for Events have changed",
      }),
    ).toBeInTheDocument();
    await userEvent.hover(screen.getByRole("button", { name: /^Setup/ }));
    expect(
      await screen.findByText(
        "This analysis still uses the settings it was saved with.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByText("Person column changed from Device ID to User ID"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Use new settings" }),
    );

    expect(
      await screen.findByText("Updated to the new event settings"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("img", {
        name: "The event settings for Events have changed",
      }),
    ).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
    expect(getHashAnalysisInfo(router.location.hash)).toMatchObject({
      "columns.person": getColumnKey("user_id"),
    });
    await waitFor(() => expect(getQueryRuns()).toHaveLength(1));

    await userEvent.click(screen.getByRole("button", { name: "Undo" }));

    expect(
      await screen.findByRole("img", {
        name: "The event settings for Events have changed",
      }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();
    expect(router.location.hash).toBe("");
  });

  describe("a session column", () => {
    const SESSION_TABLE: Table = {
      ...EVENT_TABLE,
      db: createMockDatabase({
        id: EVENT_TABLE.db_id,
        features: LibAnalysis.requiredFeatures("lifecycle"),
      }),
      event_settings: {
        ...EVENT_TABLE.event_settings,
        "columns.session": "device_id",
      },
    };

    const getLifecycleCard = (
      changes?: LibAnalysis.AnalysisChanges<"lifecycle">,
    ) => ({
      ...CARD,
      product_analysis: LibAnalysis.toJsAnalysis(
        createLifecycleAnalysis(EVENT_TABLE.id, METADATA_PROVIDER, changes),
      ),
    });

    it("doesn't warn about one the table has gained", async () => {
      setup({ tables: [SESSION_TABLE], card: getLifecycleCard() });

      expect(
        await screen.findByRole("button", { name: "Count people" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("img", {
          name: "The event settings for Events have changed",
        }),
      ).not.toBeInTheDocument();
    });

    it("can count by one the table has gained", async () => {
      const { router } = setup({
        tables: [SESSION_TABLE],
        card: getLifecycleCard(),
      });

      await userEvent.click(
        await screen.findByRole("button", { name: "Count people" }),
      );
      await userEvent.click(
        await screen.findByRole("menuitem", { name: "Sessions" }),
      );

      expect(
        await screen.findByRole("button", { name: "Count sessions" }),
      ).toBeInTheDocument();
      expect(getHashAnalysisInfo(router.location.hash)).toMatchObject({
        counting: "session",
        "columns.session": getColumnKey("device_id"),
      });
    });

    it("warns when the table has another one than the analysis", async () => {
      setup({
        tables: [SESSION_TABLE],
        card: getLifecycleCard({
          counting: "session",
          "columns.session": getColumnKey("user_id"),
        }),
      });

      expect(
        await screen.findByRole("img", {
          name: "The event settings for Events have changed",
        }),
      ).toBeInTheDocument();
      await userEvent.hover(screen.getByRole("button", { name: /^Setup/ }));
      expect(
        await screen.findByText(
          "Session column changed from User ID to Device ID",
        ),
      ).toBeInTheDocument();
    });
  });

  it("warns about a saved role column the table no longer has", async () => {
    setup({
      card: {
        ...CARD,
        product_analysis: getAnalysis({
          // A column of another table, which the event table doesn't have.
          "columns.person": getColumnUniqueKey(
            getTableQuery(SAMPLE_PROVIDER, PRODUCTS_ID),
            "CATEGORY",
          ),
        }),
      },
    });

    expect(
      await screen.findByRole("img", {
        name: "The event settings for Events have changed",
      }),
    ).toBeInTheDocument();
    await userEvent.hover(screen.getByRole("button", { name: /^Setup/ }));
    expect(
      await screen.findByText(
        "Person column changed from a deleted column to User ID",
      ),
    ).toBeInTheDocument();
  });

  it("changes the date range of an analysis whose Event time column the table no longer has", async () => {
    setup({
      card: {
        ...CARD,
        product_analysis: getAnalysis({
          // A column of another table, which the event table doesn't have.
          "columns.timestamp": getColumnUniqueKey(
            getTableQuery(SAMPLE_PROVIDER, PRODUCTS_ID),
            "CREATED_AT",
          ),
        }),
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Previous 90 days/ }),
    );
    const interval = await screen.findByLabelText("Interval");
    await userEvent.clear(interval);
    await userEvent.type(interval, "30");
    await userEvent.click(screen.getByRole("button", { name: "Apply" }));

    expect(
      await screen.findByRole("button", { name: /Previous 30 days/ }),
    ).toBeInTheDocument();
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

  describe("with content verification", () => {
    const TOKEN_FEATURES = { content_verification: true };

    it("shows a verified badge by the name of a verified analysis", async () => {
      setup({
        card: { ...CARD, moderation_reviews: [createMockModerationReview()] },
        tokenFeatures: TOKEN_FEATURES,
      });

      expect(
        await screen.findByRole("img", { name: "verified icon" }),
      ).toBeInTheDocument();
    });

    it("shows no badge by the name of an analysis that isn't verified", async () => {
      setup({ tokenFeatures: TOKEN_FEATURES });

      expect(
        await screen.findByDisplayValue("Weekly habit"),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("img", { name: "verified icon" }),
      ).not.toBeInTheDocument();
    });
  });
});
