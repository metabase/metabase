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
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupNativeDatasetEndpoint,
  setupRecentViewsAndSelectionsEndpoints,
  setupTableEndpoints,
  setupTableQueryMetadataEndpointError,
  setupTablesEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  act,
  mockGetBoundingClientRect,
  renderRoutes,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { deserializeCardFromUrl } from "metabase/common/utils/card";
import { toRouteObjects } from "metabase/router";
import * as Urls from "metabase/urls";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import type { Dataset, Field, Table } from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockColumn,
  createMockDatabase,
  createMockDataset,
  createMockDatasetData,
  createMockField,
  createMockProductAnalysis,
  createMockSegment,
  createMockTable,
  createMockUser,
} from "metabase-types/api/mocks";

import {
  getQueryEventDefinition,
  readEventDefinition,
  toJsEventDefinition,
} from "../event-definition";
import { getRoutes } from "../routes";
import {
  COHORTS_DATABASE_FEATURES,
  getHabitDrill,
  getHabitQuery,
} from "../test-utils";
import { decodeSettings, encodeSettings } from "../url-state";

registerVisualizations();

const PEOPLE_ID_FIELD = createMockField({
  id: 31,
  table_id: 3,
  name: "id",
  display_name: "ID",
  base_type: "type/Text",
  effective_type: "type/Text",
  semantic_type: "type/PK",
});

const PEOPLE_TABLE = createMockTable({
  id: 3,
  db_id: 1,
  schema: "public",
  name: "people",
  display_name: "People",
  fields: [
    PEOPLE_ID_FIELD,
    createMockField({
      id: 32,
      table_id: 3,
      name: "plan",
      display_name: "Plan",
      base_type: "type/Text",
      effective_type: "type/Text",
    }),
  ],
});

const createFields = (tableId: number, userIdOpts?: Partial<Field>) => [
  createMockField({
    id: tableId * 10 + 1,
    table_id: tableId,
    name: "created_at",
    display_name: "Created At",
    base_type: "type/DateTime",
    effective_type: "type/DateTime",
  }),
  createMockField({
    id: tableId * 10 + 2,
    table_id: tableId,
    name: "user_id",
    display_name: "User ID",
    base_type: "type/Text",
    effective_type: "type/Text",
    ...userIdOpts,
  }),
];

const SIGNED_UP_SEGMENT = createMockSegment({
  id: 1,
  table_id: 1,
  name: "Signed up",
});

const DATABASE = createMockDatabase({
  id: 1,
  features: COHORTS_DATABASE_FEATURES,
});

const SET_UP_TABLE = createMockTable({
  id: 1,
  db_id: DATABASE.id,
  db: DATABASE,
  schema: "public",
  name: "events",
  display_name: "Events",
  entity_type: "entity/EventTable",
  event_settings: {
    "columns.timestamp": "created_at",
    "columns.person": "user_id",
  },
  fields: createFields(1, {
    semantic_type: "type/FK",
    fk_target_field_id: PEOPLE_ID_FIELD.id,
    target: PEOPLE_ID_FIELD,
  }),
  segments: [SIGNED_UP_SEGMENT],
});

const PAGE_VIEWS_TABLE = createMockTable({
  id: 4,
  db_id: 1,
  schema: "public",
  name: "page_views",
  display_name: "Page views",
  entity_type: "entity/EventTable",
  event_settings: {
    "columns.timestamp": "created_at",
    "columns.person": "user_id",
  },
  fields: createFields(4),
});

const UNFINISHED_TABLE = createMockTable({
  id: 2,
  db_id: 1,
  schema: "public",
  name: "orders",
  display_name: "Orders",
  entity_type: "entity/EventTable",
  event_settings: { "columns.timestamp": "created_at" },
  fields: createFields(2),
});

const ROOT_COLLECTION = createMockCollection({ id: "root", name: "Root" });

const COLLECTION = createMockCollection({ id: 1, name: "Growth" });

const USER_ID_FIELD_ID = checkNotNull(
  SET_UP_TABLE.fields?.find((field) => field.name === "user_id"),
).id;

const METADATA_PROVIDER = createMetadataProvider({
  databaseId: SET_UP_TABLE.db_id,
  metadata: createMockMetadata({
    databases: [
      createMockDatabase({ id: SET_UP_TABLE.db_id, tables: [SET_UP_TABLE] }),
    ],
  }),
});

const getUserQuery = (filterValues: string[]) =>
  Lib.createTestQuery(METADATA_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: SET_UP_TABLE.id },
        filters: filterValues.map((value) => ({
          type: "operator",
          operator: "=",
          args: [
            { type: "column", name: "user_id" },
            { type: "literal", value },
          ],
        })),
      },
    ],
  });

const getBaseQuery = (filterValues: string[]) =>
  Lib.toJsQuery(getUserQuery(filterValues));

const getStoredSettings = (router: ReturnType<typeof setup>["router"]) =>
  decodeSettings(router?.location.hash.replace(/^#/, "") ?? "");

const NATIVE_QUERY = "SELECT 'analysis'";

type SetupOpts = {
  initialRoute: string;
  isAdmin?: boolean;
  tables?: Table[];
  dataset?: Dataset;
};

const setup = ({
  initialRoute,
  isAdmin = false,
  tables = [SET_UP_TABLE, UNFINISHED_TABLE],
  dataset = createMockDataset(),
}: SetupOpts) => {
  setupDatabasesEndpoints([DATABASE]);
  setupTablesEndpoints(tables);
  setupTableEndpoints(PEOPLE_TABLE);
  setupAdhocQueryEndpoint(dataset);
  // Tables only render the cells that fit their size.
  mockGetBoundingClientRect();
  setupNativeDatasetEndpoint({ query: NATIVE_QUERY, params: null });
  const { router } = renderRoutes(toRouteObjects(getRoutes()), {
    initialRoute,
    withUndos: true,
    storeInitialState: createMockState({
      currentUser: createMockUser({ is_superuser: isAdmin }),
    }),
  });
  return { router };
};

const SET_UP_TABLE_ROUTE = `/product-analysis/new?kind=habit&table=${SET_UP_TABLE.id}`;

const getRunRequests = () => fetchMock.callHistory.calls("path:/api/dataset");

describe("NewAnalysisPage", () => {
  it("is not found for an unknown kind of analysis", async () => {
    setup({ initialRoute: "/product-analysis/new?kind=unknown" });

    expect(
      await screen.findByText("We're a little lost..."),
    ).toBeInTheDocument();
  });

  it("starts by picking a table, and keeps it in the URL", async () => {
    const { router } = setup({
      initialRoute: "/product-analysis/new?kind=habit",
    });

    expect(
      await screen.findByRole("heading", { name: "Habit analysis" }),
    ).toBeInTheDocument();
    await userEvent.click(await screen.findByText("Events"));

    await waitFor(() =>
      expect(router?.location.search).toBe(
        `?kind=habit&table=${SET_UP_TABLE.id}`,
      ),
    );
    expect(
      await screen.findByRole("heading", { name: "Habit analysis on Events" }),
    ).toBeInTheDocument();
  });

  it("goes back to picking a table", async () => {
    const { router } = setup({
      initialRoute: "/product-analysis/new?kind=habit",
    });
    await userEvent.click(await screen.findByText("Events"));
    await screen.findByRole("heading", { name: "Habit analysis on Events" });

    act(() => router?.back());

    expect(router?.location.search).toBe("?kind=habit");
    expect(
      await screen.findByRole("heading", { name: "Habit analysis" }),
    ).toBeInTheDocument();
  });

  it("starts over when it's opened again without a table", async () => {
    const { router } = setup({
      initialRoute: "/product-analysis/new?kind=habit",
    });
    await userEvent.type(
      await screen.findByPlaceholderText("Search for tables…"),
      "page",
    );
    await userEvent.click(
      screen.getByRole("heading", { name: "Habit analysis" }),
    );
    expect(
      screen.queryByPlaceholderText("Search for tables…"),
    ).not.toBeInTheDocument();

    act(() => router?.navigate("/product-analysis/new?kind=habit"));

    expect(
      await screen.findByPlaceholderText("Search for tables…"),
    ).toHaveValue("");
  });

  it("opens on the table in the URL", async () => {
    setup({
      initialRoute: `/product-analysis/new?kind=habit&table=${SET_UP_TABLE.id}`,
    });

    expect(
      await screen.findByRole("heading", { name: "Habit analysis on Events" }),
    ).toBeInTheDocument();
    expect(screen.queryByText(/isn't set up/)).not.toBeInTheDocument();
    expect(
      screen.queryByPlaceholderText("Search for tables…"),
    ).not.toBeInTheDocument();
  });

  it("starts another table with the default settings", async () => {
    const { router } = setup({
      initialRoute: `${SET_UP_TABLE_ROUTE}#${encodeSettings({ granularity: "week" })}`,
      tables: [SET_UP_TABLE, PAGE_VIEWS_TABLE],
    });
    expect(
      await screen.findByRole("button", { name: "by week" }),
    ).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: /Events/ }));
    await userEvent.click(await screen.findByText("Page views"));

    expect(
      await screen.findByRole("heading", {
        name: "Habit analysis on Page views",
      }),
    ).toBeInTheDocument();
    expect(router?.location.search).toBe(
      `?kind=habit&table=${PAGE_VIEWS_TABLE.id}`,
    );
    expect(router?.location.hash).toBe("");
    expect(
      await screen.findByRole("button", { name: "by day" }),
    ).toBeInTheDocument();
  });

  it("asks to discard the changes to a new analysis when leaving", async () => {
    const { router } = setup({
      initialRoute: `${SET_UP_TABLE_ROUTE}#${encodeSettings({ granularity: "week" })}`,
    });
    expect(
      await screen.findByRole("button", { name: "by week" }),
    ).toBeInTheDocument();

    act(() => {
      router?.navigate("/");
    });

    expect(
      await screen.findByText("Discard your changes?"),
    ).toBeInTheDocument();
    expect(router?.location.pathname).toBe("/product-analysis/new");
  });

  it("leaves a new analysis without changes without asking", async () => {
    const { router } = setup({ initialRoute: SET_UP_TABLE_ROUTE });
    expect(
      await screen.findByRole("button", { name: "by day" }),
    ).toBeInTheDocument();

    act(() => {
      router?.navigate("/");
    });

    await waitFor(() => expect(router?.location.pathname).toBe("/"));
    expect(screen.queryByText("Discard your changes?")).not.toBeInTheDocument();
  });

  it("links someone who can set up a table to its Events tab", async () => {
    setup({
      initialRoute: `/product-analysis/new?kind=habit&table=${UNFINISHED_TABLE.id}`,
      isAdmin: true,
    });

    expect(
      await screen.findByText(
        "This table isn't set up for product analysis yet",
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Set up in Data Studio" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioData({
        databaseId: UNFINISHED_TABLE.db_id,
        schemaName: UNFINISHED_TABLE.schema,
        tableId: UNFINISHED_TABLE.id,
        tab: "events",
      }),
    );
  });

  it("shows an error when the table can't be loaded", async () => {
    setupTableQueryMetadataEndpointError(999, "Table not found");
    setup({ initialRoute: "/product-analysis/new?kind=habit&table=999" });

    expect(await screen.findByText("Table not found")).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: /Pick a table/ }),
    ).toBeInTheDocument();
  });

  it("asks an admin who can't edit the table to ask another admin", async () => {
    setup({
      initialRoute: `/product-analysis/new?kind=habit&table=${UNFINISHED_TABLE.id}`,
      isAdmin: true,
      tables: [SET_UP_TABLE, { ...UNFINISHED_TABLE, can_write: false }],
    });

    expect(
      await screen.findByText(
        "Ask an admin to set up this table in Data Studio.",
      ),
    ).toBeInTheDocument();
  });

  it("tells anyone else to ask an admin to set up a table", async () => {
    setup({
      initialRoute: `/product-analysis/new?kind=habit&table=${UNFINISHED_TABLE.id}`,
    });

    expect(
      await screen.findByText(
        "Ask an admin to set up this table in Data Studio.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: "Set up in Data Studio" }),
    ).not.toBeInTheDocument();
  });

  describe("toolbar", () => {
    it("shows the default settings", async () => {
      setup({ initialRoute: SET_UP_TABLE_ROUTE });

      expect(
        await screen.findByRole("button", { name: /Previous 90 days/ }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "by day" }),
      ).toBeInTheDocument();
      expect(screen.getByText("Count people")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: /Count people/ }),
      ).not.toBeInTheDocument();
    });

    it("reruns the analysis with a changed setting, and keeps it in the URL", async () => {
      const { router } = setup({ initialRoute: SET_UP_TABLE_ROUTE });
      expect(
        await screen.findByRole("heading", {
          name: "How many days did people show up?",
        }),
      ).toBeInTheDocument();
      await waitFor(() => expect(getRunRequests()).toHaveLength(1));

      await userEvent.click(screen.getByRole("button", { name: "by day" }));
      await userEvent.click(
        await screen.findByRole("option", { name: "Week" }),
      );

      expect(
        await screen.findByRole("heading", {
          name: "How many weeks did people show up?",
        }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "by week" }),
      ).toBeInTheDocument();
      await waitFor(() => expect(getRunRequests()).toHaveLength(2));
      expect(router?.location.search).toBe(
        `?kind=habit&table=${SET_UP_TABLE.id}`,
      );
      expect(router?.location.hash).toBe(
        `#${encodeSettings({ granularity: "week" })}`,
      );
    });

    it("reruns the analysis with a changed date range, and keeps it in the URL", async () => {
      const { router } = setup({ initialRoute: SET_UP_TABLE_ROUTE });
      await waitFor(() => expect(getRunRequests()).toHaveLength(1));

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
      expect(router?.location.hash).toBe(
        `#${encodeSettings({ date_range: "past30days" })}`,
      );
      await waitFor(() => expect(getRunRequests()).toHaveLength(2));
    });

    it("offers no date filter that can't be stored", async () => {
      setup({ initialRoute: SET_UP_TABLE_ROUTE });

      await userEvent.click(
        await screen.findByRole("button", { name: /Previous 90 days/ }),
      );
      await userEvent.click(
        await screen.findByRole("button", { name: "Back" }),
      );
      await userEvent.click(await screen.findByText("Exclude…"));

      expect(await screen.findByText("Days of the week…")).toBeInTheDocument();
      expect(screen.queryByText("Empty values")).not.toBeInTheDocument();
      expect(screen.queryByText("Not empty values")).not.toBeInTheDocument();
    });

    it("opens with the settings in the URL", async () => {
      setup({
        initialRoute: `${SET_UP_TABLE_ROUTE}#${encodeSettings({ granularity: "week" })}`,
      });

      expect(
        await screen.findByRole("button", { name: "by week" }),
      ).toBeInTheDocument();
    });

    it("opens with the default settings when the URL's are broken", async () => {
      setup({ initialRoute: `${SET_UP_TABLE_ROUTE}#not-settings` });

      expect(
        await screen.findByRole("button", { name: "by day" }),
      ).toBeInTheDocument();
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    });

    it("adds the first filter from the Filters button, and then shows the filters", async () => {
      setup({ initialRoute: SET_UP_TABLE_ROUTE });
      const filtersButton = await screen.findByRole("button", {
        name: "Filters",
      });
      await waitFor(() => expect(filtersButton).toBeEnabled());
      expect(screen.queryByTestId("filters-count")).not.toBeInTheDocument();

      await userEvent.click(filtersButton);
      await userEvent.click(await screen.findByText("Created At"));
      await userEvent.click(await screen.findByText("Today"));

      expect(
        await screen.findByRole("button", { name: "1 filter" }),
      ).toHaveAttribute("aria-pressed", "true");
      expect(
        within(screen.getByTestId("analysis-filters"))
          .getAllByTestId("filter-pill")
          .map((pill) => pill.textContent),
      ).toEqual(["Created At is today"]);
    });

    it("hides the filters when the last one is removed", async () => {
      setup({
        initialRoute: `${SET_UP_TABLE_ROUTE}#${encodeSettings({ base_query: getBaseQuery(["u1"]) })}`,
      });
      await userEvent.click(
        await screen.findByRole("button", { name: "1 filter" }),
      );

      await userEvent.click(
        within(screen.getByTestId("filter-pill")).getByLabelText("Remove"),
      );

      expect(
        await screen.findByRole("button", { name: "Filters" }),
      ).toBeInTheDocument();
      expect(screen.queryByTestId("analysis-filters")).not.toBeInTheDocument();
    });

    it("offers the columns of a table the event table links to", async () => {
      setup({ initialRoute: SET_UP_TABLE_ROUTE });
      const filtersButton = await screen.findByRole("button", {
        name: "Filters",
      });
      await waitFor(() => expect(filtersButton).toBeEnabled());

      await userEvent.click(filtersButton);

      await userEvent.click(await screen.findByText("User"));

      expect(await screen.findByText("Plan")).toBeInTheDocument();
    });

    it("counts the filters in the URL, and shows them on the Filters button", async () => {
      setup({
        initialRoute: `${SET_UP_TABLE_ROUTE}#${encodeSettings({ base_query: getBaseQuery(["u1", "u2"]) })}`,
      });

      expect(await screen.findByTestId("filters-count")).toHaveTextContent("2");
      expect(screen.queryByTestId("analysis-filters")).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("button", { name: "2 filters" }));

      expect(
        within(screen.getByTestId("analysis-filters"))
          .getAllByTestId("filter-pill")
          .map((pill) => pill.textContent),
      ).toEqual(["User ID is u1", "User ID is u2"]);

      await userEvent.click(screen.getByRole("button", { name: "2 filters" }));

      expect(screen.queryByTestId("analysis-filters")).not.toBeInTheDocument();
    });

    it("reruns the analysis without a removed filter, and keeps it in the URL", async () => {
      const { router } = setup({
        initialRoute: `${SET_UP_TABLE_ROUTE}#${encodeSettings({ base_query: getBaseQuery(["u1", "u2"]) })}`,
      });
      await waitFor(() => expect(getRunRequests()).toHaveLength(1));
      await userEvent.click(
        await screen.findByRole("button", { name: "2 filters" }),
      );

      const [firstPill] = screen.getAllByTestId("filter-pill");
      await userEvent.click(within(firstPill).getByLabelText("Remove"));

      await waitFor(() => expect(getRunRequests()).toHaveLength(2));
      // The remaining filter, then the date range's.
      expect(await getRunRequests()[1].request?.json()).toMatchObject({
        stages: [
          {
            filters: [
              ["=", {}, ["field", {}, USER_ID_FIELD_ID], "u2"],
              expect.anything(),
            ],
          },
          {},
        ],
      });
      expect(
        screen.getByRole("button", { name: "1 filter" }),
      ).toBeInTheDocument();
      expect(
        screen.getAllByTestId("filter-pill").map((pill) => pill.textContent),
      ).toEqual(["User ID is u2"]);
      expect(getStoredSettings(router)).toMatchObject({
        base_query: {
          stages: [
            { filters: [["=", {}, ["field", {}, USER_ID_FIELD_ID], "u2"]] },
          ],
        },
      });
    });

    it("undoes a change with browser back, and redoes it with forward", async () => {
      const { router } = setup({ initialRoute: SET_UP_TABLE_ROUTE });
      await userEvent.click(
        await screen.findByRole("button", { name: "by day" }),
      );
      await userEvent.click(
        await screen.findByRole("option", { name: "Week" }),
      );
      expect(
        await screen.findByRole("button", { name: "by week" }),
      ).toBeInTheDocument();

      act(() => router?.back());
      expect(
        await screen.findByRole("button", { name: "by day" }),
      ).toBeInTheDocument();

      act(() => router?.forward());
      expect(
        await screen.findByRole("button", { name: "by week" }),
      ).toBeInTheDocument();
    });
  });

  describe("segments", () => {
    it("shows and hides the event table's segments", async () => {
      setup({ initialRoute: SET_UP_TABLE_ROUTE });
      const segmentsButton = await screen.findByRole("button", {
        name: "Event segments",
      });
      await waitFor(() => expect(segmentsButton).toBeEnabled());
      expect(segmentsButton).toHaveAttribute("aria-pressed", "false");
      expect(
        screen.queryByRole("region", { name: "Event segments" }),
      ).not.toBeInTheDocument();

      await userEvent.click(segmentsButton);

      expect(segmentsButton).toHaveAttribute("aria-pressed", "true");
      expect(
        within(
          screen.getByRole("region", { name: "Event segments" }),
        ).getByRole("listitem", { name: "Signed up" }),
      ).toBeInTheDocument();

      await userEvent.click(segmentsButton);

      expect(
        screen.queryByRole("region", { name: "Event segments" }),
      ).not.toBeInTheDocument();
    });

    it("reruns the analysis filtered by a segment from the panel, and shows the filters", async () => {
      setup({ initialRoute: SET_UP_TABLE_ROUTE });
      const segmentsButton = await screen.findByRole("button", {
        name: "Event segments",
      });
      await waitFor(() => expect(segmentsButton).toBeEnabled());
      await waitFor(() => expect(getRunRequests()).toHaveLength(1));

      await userEvent.click(segmentsButton);
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "Signed up" })).getByRole(
          "button",
          { name: "Segment actions" },
        ),
      );
      await userEvent.click(
        await screen.findByRole("menuitem", {
          name: /Filter by this segment/,
        }),
      );

      expect(
        await screen.findByRole("button", { name: "1 filter" }),
      ).toHaveAttribute("aria-pressed", "true");
      expect(
        within(screen.getByTestId("analysis-filters"))
          .getAllByTestId("filter-pill")
          .map((pill) => pill.textContent),
      ).toEqual(["Signed up"]);
      await waitFor(() => expect(getRunRequests()).toHaveLength(2));
    });
  });

  describe("drill", () => {
    const DRILL = getHabitDrill(
      getHabitQuery(SET_UP_TABLE, METADATA_PROVIDER),
      6,
    );
    const DRILL_LABEL = "People active on 6 days";
    const DRILLED_ROUTE = `${SET_UP_TABLE_ROUTE}#${encodeSettings({ drill: DRILL })}`;
    // The modal's title reads the clicked value from the chart's result, and
    // the page answers every query with the same result.
    const PERIODS_COLUMN = createMockColumn({
      name: "periods",
      base_type: "type/Integer",
    });
    const DRILL_DATASET = createMockDataset({
      data: { cols: [PERIODS_COLUMN] },
    });

    it("lists the drilled cell's people in a modal named for the cell, with their days active", async () => {
      setup({
        initialRoute: DRILLED_ROUTE,
        dataset: createMockDataset({
          data: {
            cols: [
              PERIODS_COLUMN,
              createMockColumn({ name: "user_id", display_name: "User ID" }),
            ],
            rows: [[6, "user_42"]],
          },
        }),
      });
      const dialog = await screen.findByRole("dialog", { name: DRILL_LABEL });

      expect(await within(dialog).findByText("user_42")).toBeInTheDocument();
      expect(within(dialog).getByText("Days active")).toBeInTheDocument();
    });

    it("says how many people it shows, and when there are more", async () => {
      setup({
        initialRoute: DRILLED_ROUTE,
        dataset: { ...DRILL_DATASET, row_count: 2000 },
      });
      const dialog = await screen.findByRole("dialog", { name: DRILL_LABEL });

      expect(
        await within(dialog).findByText("Showing first 2,000 rows"),
      ).toBeInTheDocument();
    });

    it("goes back to the result when the modal closes, and comes back with browser back", async () => {
      const { router } = setup({
        initialRoute: DRILLED_ROUTE,
        dataset: DRILL_DATASET,
      });
      const dialog = await screen.findByRole("dialog", { name: DRILL_LABEL });

      await userEvent.click(
        within(dialog).getByRole("button", { name: "Close" }),
      );

      await waitFor(() =>
        expect(
          screen.queryByRole("dialog", { name: DRILL_LABEL }),
        ).not.toBeInTheDocument(),
      );
      expect(router?.location.hash).toBe("");

      act(() => router?.back());
      expect(
        await screen.findByRole("dialog", { name: DRILL_LABEL }),
      ).toBeInTheDocument();
    });

    it("opens the drilled people as a SQL question", async () => {
      const { router } = setup({
        initialRoute: DRILLED_ROUTE,
        dataset: DRILL_DATASET,
      });
      const dialog = await screen.findByRole("dialog", { name: DRILL_LABEL });
      const button = within(dialog).getByRole("button", {
        name: "Open as a SQL question",
      });

      await waitFor(() => expect(button).toBeEnabled());
      await userEvent.click(button);

      await waitFor(() => expect(router?.location.pathname).toBe("/question"));
      const card = deserializeCardFromUrl(
        router?.location.hash.replace(/^#/, "") ?? "",
      );
      expect(card.display).toBe("table");
      expect(card.dataset_query).toMatchObject({
        stages: [{ native: NATIVE_QUERY }],
      });
    });
  });

  describe("setup panel", () => {
    const ACTIVE_EVENT_TITLE = "What event counts as showing up?";

    const getActiveEvent = () =>
      screen.getByRole("group", { name: ACTIVE_EVENT_TITLE });

    it("opens with the setup panel, where any event counts as showing up", async () => {
      setup({ initialRoute: SET_UP_TABLE_ROUTE });

      const panel = await screen.findByRole("region", { name: "Setup" });
      expect(
        within(panel).getByRole("heading", { name: "Setup" }),
      ).toBeInTheDocument();
      expect(within(panel).queryByRole("tab")).not.toBeInTheDocument();
      expect(
        within(getActiveEvent()).getByText("Any event"),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Setup" })).toHaveAttribute(
        "aria-pressed",
        "true",
      );
    });

    it("reruns the analysis with an active event, and keeps it in the URL", async () => {
      const { router } = setup({ initialRoute: SET_UP_TABLE_ROUTE });
      await waitFor(() => expect(getRunRequests()).toHaveLength(1));

      await userEvent.click(
        within(await screen.findByRole("region", { name: "Setup" })).getByText(
          "Any event",
        ),
      );
      await userEvent.click(await screen.findByText("Created At"));
      await userEvent.click(await screen.findByText("Today"));
      await userEvent.click(screen.getByRole("button", { name: "Done" }));

      expect(
        within(getActiveEvent()).getByText("Created At is today"),
      ).toBeInTheDocument();
      await waitFor(() => expect(getRunRequests()).toHaveLength(2));
      const event = readEventDefinition(
        getStoredSettings(router)["habit.active"],
      );
      expect(event?.name).toBeNull();
      expect(event?.conditions).toHaveLength(1);
    });

    it("opens with the active event in the URL, and removes it", async () => {
      const activeEvent = toJsEventDefinition(
        getQueryEventDefinition(getUserQuery(["u1"]), "Signed up"),
      );
      const { router } = setup({
        initialRoute: `${SET_UP_TABLE_ROUTE}#${encodeSettings({ "habit.active": activeEvent })}`,
      });
      await screen.findByRole("region", { name: "Setup" });
      await waitFor(() => expect(getRunRequests()).toHaveLength(1));
      expect(
        within(getActiveEvent()).getByText("Signed up"),
      ).toBeInTheDocument();

      await userEvent.click(
        within(getActiveEvent()).getByRole("button", { name: "Remove" }),
      );

      expect(
        within(getActiveEvent()).getByText("Any event"),
      ).toBeInTheDocument();
      expect(getStoredSettings(router)["habit.active"]).toBeNull();
      await waitFor(() => expect(getRunRequests()).toHaveLength(2));
    });

    it("reruns the analysis with percent values, and keeps them in the URL", async () => {
      const { router } = setup({ initialRoute: SET_UP_TABLE_ROUTE });
      await waitFor(() => expect(getRunRequests()).toHaveLength(1));
      const values = await screen.findByRole("radiogroup", {
        name: "What value do you want to see?",
      });
      expect(
        within(values).getByRole("radio", { name: "People" }),
      ).toBeChecked();

      await userEvent.click(
        within(values).getByRole("radio", { name: "Percent of total" }),
      );

      expect(
        within(values).getByRole("radio", { name: "Percent of total" }),
      ).toBeChecked();
      expect(getStoredSettings(router)["habit.values"]).toBe("percent");
      await waitFor(() => expect(getRunRequests()).toHaveLength(2));
    });

    it("closes, and reopens from the toolbar", async () => {
      setup({ initialRoute: SET_UP_TABLE_ROUTE });
      const panel = await screen.findByRole("region", { name: "Setup" });

      await userEvent.click(
        within(panel).getByRole("button", { name: "Close" }),
      );
      expect(
        screen.queryByRole("region", { name: "Setup" }),
      ).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Setup" })).toHaveAttribute(
        "aria-pressed",
        "false",
      );

      await userEvent.click(screen.getByRole("button", { name: "Setup" }));
      expect(screen.getByRole("region", { name: "Setup" })).toBeInTheDocument();
    });

    it("resizes between 240 and 640 pixels from its right edge", async () => {
      // jsdom doesn't implement pointer capture.
      Element.prototype.setPointerCapture = jest.fn<void, [number]>();
      Element.prototype.releasePointerCapture = jest.fn<void, [number]>();
      setup({ initialRoute: SET_UP_TABLE_ROUTE });
      const panel = await screen.findByRole("region", { name: "Setup" });
      const handle = within(panel).getByRole("separator");
      const drag = (toX: number) =>
        userEvent.pointer([
          {
            keys: "[MouseLeft>]",
            target: handle,
            coords: { x: 0, clientX: 0 },
          },
          { target: handle, coords: { x: toX, clientX: toX } },
          { keys: "[/MouseLeft]", target: handle },
        ]);

      await drag(100);
      expect(panel).toHaveStyle({ width: "460px" });
      await drag(1000);
      expect(panel).toHaveStyle({ width: "640px" });
      await drag(-1000);
      expect(panel).toHaveStyle({ width: "240px" });
    });

    it("isn't there without a table", async () => {
      setup({ initialRoute: "/product-analysis/new?kind=habit" });

      expect(
        await screen.findByRole("button", { name: "Setup" }),
      ).toBeDisabled();
      expect(
        screen.queryByRole("region", { name: "Setup" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("cohorts", () => {
    const COHORTS_ROUTE = `/product-analysis/new?kind=cohorts&table=${SET_UP_TABLE.id}`;

    const COHORTS_DATASET = createMockDataset({
      data: createMockDatasetData({
        cols: [
          createMockColumn({
            name: "cohort",
            base_type: "type/DateTime",
            effective_type: "type/DateTime",
            unit: "week",
          }),
          createMockColumn({ name: "offset", base_type: "type/Integer" }),
          createMockColumn({ name: "cohort_size", base_type: "type/Integer" }),
          createMockColumn({ name: "retained", base_type: "type/Integer" }),
          createMockColumn({ name: "avg_events", base_type: "type/Float" }),
        ],
        rows: [
          ["2026-01-04T00:00:00Z", 0, 10, 10, 3],
          ["2026-01-04T00:00:00Z", 1, 10, 5, 2],
        ],
      }),
    });

    describe("on a database that can't run cohorts", () => {
      const UNSUPPORTED_TABLE: Table = {
        ...SET_UP_TABLE,
        db: createMockDatabase({
          id: DATABASE.id,
          features: COHORTS_DATABASE_FEATURES.filter(
            (feature) => feature !== "row-generators",
          ),
        }),
      };

      it("says so, and builds and runs nothing", async () => {
        setup({ initialRoute: COHORTS_ROUTE, tables: [UNSUPPORTED_TABLE] });

        expect(
          await screen.findByRole("heading", {
            name: "This table's database doesn't support this kind of analysis.",
          }),
        ).toBeInTheDocument();
        expect(
          screen.getByText("Pick a table from another database."),
        ).toBeInTheDocument();
        expect(
          screen.queryByRole("heading", {
            name: "Do people keep coming back?",
          }),
        ).not.toBeInTheDocument();
        expect(
          screen.queryByText("What marks the start of a cohort?"),
        ).not.toBeInTheDocument();
        expect(getRunRequests()).toHaveLength(0);
      });

      it("still runs a kind that the database supports", async () => {
        setup({
          initialRoute: `/product-analysis/new?kind=habit&table=${UNSUPPORTED_TABLE.id}`,
          tables: [UNSUPPORTED_TABLE],
        });

        await waitFor(() => expect(getRunRequests()).toHaveLength(1));
        expect(
          screen.queryByText(/doesn't support this kind of analysis/),
        ).not.toBeInTheDocument();
      });
    });

    it("asks whether people keep coming back, by week, with no breakout", async () => {
      setup({ initialRoute: COHORTS_ROUTE });

      expect(
        await screen.findByRole("heading", {
          name: "Do people keep coming back?",
        }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("heading", {
          name: "Cohort retention analysis on Events",
        }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "by week" }),
      ).toBeInTheDocument();
      expect(screen.getByText("Count people")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Break out" }),
      ).not.toBeInTheDocument();
    });

    it("can run by day, week or month", async () => {
      const { router } = setup({ initialRoute: COHORTS_ROUTE });

      await userEvent.click(
        await screen.findByRole("button", { name: "by week" }),
      );

      expect(
        (await screen.findAllByRole("option")).map(
          (option) => option.textContent,
        ),
      ).toEqual(["Day", "Week", "Month"]);

      await userEvent.click(screen.getByRole("option", { name: "Month" }));

      expect(
        await screen.findByRole("button", { name: "by month" }),
      ).toBeInTheDocument();
      expect(getStoredSettings(router)).toEqual({ granularity: "month" });
    });

    it("shows the result as a cohort table", async () => {
      setup({ initialRoute: COHORTS_ROUTE, dataset: COHORTS_DATASET });

      const table = await screen.findByRole("table", { name: "Cohorts" });

      expect(
        within(table)
          .getAllByRole("columnheader")
          .map((header) => header.textContent),
      ).toEqual(["Cohort", "Initial count", "Week 0", "Week 1"]);
      expect(
        within(table)
          .getAllByRole("cell")
          .map((cell) => cell.textContent),
      ).toEqual(["10", "100%", "50%"]);
    });

    it("opens with the setup panel, where any event starts a cohort and counts as returning", async () => {
      setup({ initialRoute: COHORTS_ROUTE });

      const panel = await screen.findByRole("region", { name: "Setup" });

      expect(
        within(
          within(panel).getByRole("group", {
            name: "What marks the start of a cohort?",
          }),
        ).getByText("Any event"),
      ).toBeInTheDocument();
      expect(
        within(
          within(panel).getByRole("group", {
            name: "What do they have to do to count as returning?",
          }),
        ).getByText("Any event"),
      ).toBeInTheDocument();
      expect(
        within(panel).getByRole("radio", { name: "In that week" }),
      ).toBeChecked();
    });

    it("reruns the analysis with a changed return rule, and keeps it in the URL", async () => {
      const { router } = setup({ initialRoute: COHORTS_ROUTE });
      await waitFor(() => expect(getRunRequests()).toHaveLength(1));

      await userEvent.click(
        await screen.findByRole("radio", { name: "In that week or later" }),
      );

      await waitFor(() => expect(getRunRequests()).toHaveLength(2));
      expect(getStoredSettings(router)).toEqual({
        "cohorts.return_rule": "or-later",
      });
    });

    const SHOW_EMPTY_PERIODS = "Show periods after the last event";

    const openDateRange = async () =>
      userEvent.click(
        await screen.findByRole("button", { name: /Previous 90 days/ }),
      );

    it("offers the periods after the last event with the date range, and applies them together", async () => {
      const { router } = setup({ initialRoute: COHORTS_ROUTE });
      const panel = await screen.findByRole("region", { name: "Setup" });
      expect(
        within(panel).queryByRole("switch", { name: SHOW_EMPTY_PERIODS }),
      ).not.toBeInTheDocument();

      await openDateRange();
      const showEmptyPeriods = await screen.findByRole("switch", {
        name: SHOW_EMPTY_PERIODS,
      });
      expect(showEmptyPeriods).not.toBeChecked();
      expect(showEmptyPeriods).toHaveAccessibleDescription(
        /Turn this on if the data really stops there/,
      );

      await userEvent.click(showEmptyPeriods);

      expect(showEmptyPeriods).toBeChecked();
      expect(getStoredSettings(router)).toEqual({});

      await userEvent.click(screen.getByRole("button", { name: "Apply" }));

      expect(getStoredSettings(router)).toEqual({
        "cohorts.show_empty_periods": true,
      });
    });

    it("offers the periods after the last event for a current range, which the picker applies with no Apply button", async () => {
      const { router } = setup({
        initialRoute: `${COHORTS_ROUTE}#${encodeSettings({ date_range: "thisyear" })}`,
      });

      await userEvent.click(
        await screen.findByRole("button", { name: /This year/ }),
      );
      await userEvent.click(
        await screen.findByRole("switch", { name: SHOW_EMPTY_PERIODS }),
      );
      await userEvent.click(screen.getByRole("button", { name: "Apply" }));

      expect(getStoredSettings(router)).toEqual({
        date_range: "thisyear",
        "cohorts.show_empty_periods": true,
      });
    });

    it("forgets a change to the periods after the last event that wasn't applied", async () => {
      const { router } = setup({ initialRoute: COHORTS_ROUTE });

      await openDateRange();
      await userEvent.click(
        await screen.findByRole("switch", { name: SHOW_EMPTY_PERIODS }),
      );
      await userEvent.keyboard("{Escape}");
      await waitFor(() =>
        expect(
          screen.queryByRole("switch", { name: SHOW_EMPTY_PERIODS }),
        ).not.toBeInTheDocument(),
      );
      await openDateRange();

      expect(
        await screen.findByRole("switch", { name: SHOW_EMPTY_PERIODS }),
      ).not.toBeChecked();
      expect(getStoredSettings(router)).toEqual({});
    });

    it("doesn't offer the periods after the last event while a date range with no end is picked", async () => {
      setup({ initialRoute: COHORTS_ROUTE });

      await openDateRange();
      await userEvent.click(
        await screen.findByRole("button", { name: "Back" }),
      );
      await userEvent.click(await screen.findByText("Fixed date range…"));

      expect(
        await screen.findByRole("switch", { name: SHOW_EMPTY_PERIODS }),
      ).toBeInTheDocument();

      await userEvent.click(screen.getByRole("tab", { name: "After" }));

      expect(
        screen.queryByRole("switch", { name: SHOW_EMPTY_PERIODS }),
      ).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Apply" })).toBeInTheDocument();
    });
  });

  describe("saving", () => {
    it("saves the analysis as a card, and opens it", async () => {
      const savedCard = createMockCard({
        id: 1,
        name: "Habit analysis on Events",
        type: "product-analysis",
        table_id: SET_UP_TABLE.id,
        product_analysis: createMockProductAnalysis({
          base_query: getBaseQuery([]),
        }),
      });
      setupCardCreateEndpoint();
      setupCardEndpoints(savedCard);
      setupCardQueryEndpoints(savedCard, createMockDataset());
      setupCollectionByIdEndpoint({ collections: [COLLECTION] });
      setupCollectionsEndpoints({
        collections: [COLLECTION],
        rootCollection: ROOT_COLLECTION,
      });
      setupRecentViewsAndSelectionsEndpoints([]);
      setupRecentViewsAndSelectionsEndpoints([], ["selections"]);
      const { router } = setup({ initialRoute: SET_UP_TABLE_ROUTE });
      await waitFor(() => expect(getRunRequests()).toHaveLength(1));

      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      expect(
        await screen.findByRole("heading", { name: "Save new analysis" }),
      ).toBeInTheDocument();
      expect(screen.getByLabelText("Name")).toHaveValue(
        "Habit analysis on Events",
      );
      await userEvent.click(screen.getByTestId("save-question-button"));

      await waitFor(() =>
        expect(router?.location.pathname).toBe("/product-analysis/1"),
      );
      const [request] = await findRequestBodies({
        method: "POST",
        urlSuffix: "/api/card",
      });
      expect(request).toMatchObject({
        name: "Habit analysis on Events",
        type: "product-analysis",
        product_analysis: {
          kind: "habit",
          date_range: "past90days",
          granularity: "day",
          "columns.person": expect.any(String),
          "columns.timestamp": expect.any(String),
        },
      });
      expect(request).not.toHaveProperty("dataset_query");
      expect(await screen.findByText("Saved")).toBeInTheDocument();
      expect(screen.getByText("Add this to a dashboard")).toBeInTheDocument();
    });
  });
});
