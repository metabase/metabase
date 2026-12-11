import userEvent from "@testing-library/user-event";

import {
  setupCardEndpoints,
  setupCardQueryMetadataEndpoint,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupDashboardEndpoints,
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import {
  createMockDashboardState,
  createMockState,
  createMockStoreDashboard,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { SIDEBAR_NAME } from "metabase/dashboard/constants";
import { MockDashboardContext } from "metabase/dashboard/context/mock-context";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Card,
  Dashboard,
  DashboardTabId,
  DatasetColumn,
  Parameter,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockCollectionItem,
  createMockColumn,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardTab,
  createMockDataset,
  createMockDatasetData,
  createMockParameter,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { ClickBehaviorSidebar } from "./ClickBehaviorSidebar";

const FIRST_TAB = createMockDashboardTab({ id: 900, name: "first" });
const SECOND_TAB = createMockDashboardTab({ id: 901, name: "second" });
const REMOVED_TAB_ID = 999;

const TARGET_DASHBOARD = createMockDashboard({
  id: 2,
  name: "Target dashboard",
  tabs: [FIRST_TAB, SECOND_TAB],
});

const SINGLE_TAB_TARGET_DASHBOARD = createMockDashboard({
  ...TARGET_DASHBOARD,
  tabs: [FIRST_TAB],
});

interface SetupOpts {
  tabId: DashboardTabId;
  targetDashboard?: Dashboard;
}

function setup({ tabId, targetDashboard = TARGET_DASHBOARD }: SetupOpts) {
  const dashcard = createMockDashboardCard({
    card: createMockCard({ display: "line" }),
    visualization_settings: {
      click_behavior: {
        type: "link",
        linkType: "dashboard",
        targetId: targetDashboard.id,
        tabId,
        parameterMapping: {},
      },
    },
  });
  const dashboard = createMockDashboard({ id: 1, dashcards: [dashcard] });

  setupDashboardEndpoints(targetDashboard);

  const { store } = renderWithProviders(
    <MockDashboardContext dashboardId={dashboard.id} dashboard={dashboard}>
      <ClickBehaviorSidebar />
    </MockDashboardContext>,
    {
      storeInitialState: createMockState({
        dashboard: createMockDashboardState({
          dashboardId: dashboard.id,
          dashboards: {
            [dashboard.id]: { ...dashboard, dashcards: [dashcard.id] },
          },
          dashcards: { [dashcard.id]: dashcard },
          sidebar: {
            name: SIDEBAR_NAME.clickBehavior,
            props: { dashcardId: dashcard.id },
          },
        }),
      }),
    },
  );

  const getStoredClickBehavior = () =>
    store.getState().dashboard.dashcards[dashcard.id].visualization_settings
      ?.click_behavior;

  return { getStoredClickBehavior };
}

const ID_PARAMETER = createMockParameter({
  id: "50c9eac6",
  name: "ID",
  slug: "id",
  type: "id",
});

// Like a Postgres table whose `uuid` column is marked as the primary key and
// whose integer `id` column is not
const TABLE_COLUMNS = [
  createMockColumn({
    name: "id",
    display_name: "ID",
    base_type: "type/Integer",
    effective_type: "type/Integer",
    semantic_type: null,
  }),
  createMockColumn({
    name: "uuid",
    display_name: "UUID",
    base_type: "type/UUID",
    effective_type: "type/UUID",
    semantic_type: "type/PK",
  }),
  createMockColumn({
    name: "string",
    display_name: "String",
    base_type: "type/Text",
    effective_type: "type/Text",
    semantic_type: null,
  }),
];

const TABLE_CARD_ID = 2;

function setupTableDashcard() {
  const dashcard = createMockDashboardCard({
    card_id: TABLE_CARD_ID,
    card: createMockCard({ id: TABLE_CARD_ID, display: "table" }),
  });
  const dashboard = createMockDashboard({
    id: 1,
    dashcards: [dashcard],
    parameters: [ID_PARAMETER],
  });

  renderWithProviders(
    <MockDashboardContext dashboardId={dashboard.id} dashboard={dashboard}>
      <ClickBehaviorSidebar />
    </MockDashboardContext>,
    {
      storeInitialState: createMockState({
        dashboard: createMockDashboardState({
          dashboardId: dashboard.id,
          dashboards: {
            [dashboard.id]: { ...dashboard, dashcards: [dashcard.id] },
          },
          dashcards: { [dashcard.id]: dashcard },
          dashcardData: {
            [dashcard.id]: {
              [TABLE_CARD_ID]: createMockDataset({
                data: createMockDatasetData({
                  cols: TABLE_COLUMNS,
                  rows: [[1, "4f01dcfd-13f7-430c-8e6f-e505c0851027", "a"]],
                }),
              }),
            },
          },
          sidebar: {
            name: SIDEBAR_NAME.clickBehavior,
            props: { dashcardId: dashcard.id },
          },
        }),
      }),
    },
  );
}

describe("ClickBehaviorSidebar", () => {
  it("should offer a UUID primary key column for an ID filter in 'Update a dashboard filter' click behavior (metabase#15170)", async () => {
    setupTableDashcard();

    await userEvent.click(await screen.findByText("UUID"));
    await userEvent.click(screen.getByText("Update a dashboard filter"));
    const filters = await screen.findByTestId("unset-click-mappings");
    expect(screen.getByText("Available filters")).toBeVisible();
    await userEvent.click(within(filters).getByRole("button", { name: "ID" }));

    const listbox = await screen.findByRole("listbox");
    expect(within(listbox).getByRole("option", { name: "UUID" })).toBeVisible();
    expect(
      within(listbox).queryByRole("option", { name: "String" }),
    ).not.toBeInTheDocument();
  });

  describe("link to a dashboard tab", () => {
    it("should allow saving when the selected tab exists", async () => {
      setup({ tabId: SECOND_TAB.id });

      expect(
        await screen.findByLabelText("Select a dashboard tab"),
      ).toHaveValue(SECOND_TAB.name);
      expect(screen.getByRole("button", { name: "Done" })).toBeEnabled();
    });

    it("should not allow saving when the selected tab has been removed", async () => {
      setup({ tabId: REMOVED_TAB_ID });

      expect(
        await screen.findByText("The selected tab is no longer available"),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Done" })).toBeDisabled();
    });

    it("should allow saving after the user picks a new tab for a removed one", async () => {
      const { getStoredClickBehavior } = setup({ tabId: REMOVED_TAB_ID });

      expect(
        await screen.findByText("The selected tab is no longer available"),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Done" })).toBeDisabled();

      await userEvent.click(screen.getByLabelText("Select a dashboard tab"));
      await userEvent.click(
        await screen.findByRole("option", { name: SECOND_TAB.name }),
      );

      expect(
        screen.queryByText("The selected tab is no longer available"),
      ).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Done" })).toBeEnabled();
      expect(getStoredClickBehavior()).toMatchObject({ tabId: SECOND_TAB.id });
    });

    it("should allow saving when the selected tab has been removed and one tab is left", async () => {
      setup({
        tabId: REMOVED_TAB_ID,
        targetDashboard: SINGLE_TAB_TARGET_DASHBOARD,
      });

      expect(
        await screen.findByText(
          "Pass values to this dashboard's filters (optional)",
        ),
      ).toBeInTheDocument();
      expect(
        screen.queryByLabelText("Select a dashboard tab"),
      ).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Done" })).toBeEnabled();
    });

    it("should rewrite a removed tab to the only tab left in the dashcard settings", async () => {
      const { getStoredClickBehavior } = setup({
        tabId: REMOVED_TAB_ID,
        targetDashboard: SINGLE_TAB_TARGET_DASHBOARD,
      });

      await waitFor(() =>
        expect(getStoredClickBehavior()).toMatchObject({
          type: "link",
          linkType: "dashboard",
          targetId: SINGLE_TAB_TARGET_DASHBOARD.id,
          tabId: FIRST_TAB.id,
        }),
      );
    });
  });
});

const TEMPORAL_UNIT_PARAMETER = createMockParameter({
  id: "1",
  name: "Time grouping",
  slug: "unit_of_time",
  type: "temporal-unit",
  sectionId: "temporal-unit",
});

const TEXT_PARAMETER = createMockParameter({
  id: "2",
  name: "Text",
  slug: "text",
  type: "string/=",
  sectionId: "string",
});

const CREATED_AT_COLUMN = createMockColumn({
  name: "CREATED_AT",
  display_name: "Created At: Month",
  base_type: "type/DateTime",
  effective_type: "type/DateTime",
  unit: "month",
});

const COUNT_COLUMN = createMockColumn({
  name: "count",
  display_name: "Count",
  base_type: "type/BigInteger",
  effective_type: "type/BigInteger",
});

const UNIT_COLUMN = createMockColumn({
  name: "UNIT",
  display_name: "UNIT",
  base_type: "type/Text",
  effective_type: "type/Text",
});

const BREAKOUT_COLUMNS = [CREATED_AT_COLUMN, COUNT_COLUMN];
const WITH_UNIT_COLUMNS = [CREATED_AT_COLUMN, COUNT_COLUMN, UNIT_COLUMN];

const SAMPLE_DATABASE = createSampleDatabase();

const SQL_CARD = createMockCard({
  id: 10,
  name: "SQL query with a text parameter",
  display: "table",
  dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
    query: "SELECT * FROM PRODUCTS WHERE CATEGORY = {{category}}",
    templateTags: {
      category: {
        type: "text",
        name: "category",
        "display-name": "Category",
      },
    },
  }),
});

// Listed before the SQL question in the picker, so picking the wrong item
// links to a question without variables
const OTHER_CARD = createMockCard({
  id: 11,
  name: "Orders question",
  display: "table",
});

const PICKER_ROOT_COLLECTION = createMockCollection({
  ...ROOT_COLLECTION,
  can_write: true,
});

function setupQuestionPickerEndpoints() {
  setupCollectionsEndpoints({ collections: [PICKER_ROOT_COLLECTION] });
  setupCollectionByIdEndpoint({ collections: [PICKER_ROOT_COLLECTION] });
  setupCollectionItemsEndpoint({
    collection: PICKER_ROOT_COLLECTION,
    collectionItems: [OTHER_CARD, SQL_CARD].map((card) =>
      createMockCollectionItem({
        id: card.id,
        name: card.name,
        model: "card",
        display: card.display,
        collection_id: null,
      }),
    ),
  });
  setupSearchEndpoints([]);
  setupRecentViewsAndSelectionsEndpoints([]);
  setupCardEndpoints(OTHER_CARD);
  setupCardQueryMetadataEndpoint(
    OTHER_CARD,
    createMockCardQueryMetadata({ databases: [SAMPLE_DATABASE] }),
  );
}

interface TemporalUnitSetupOpts {
  parameters: Parameter[];
  columns: DatasetColumn[];
}

function setupTemporalUnitDashboard({
  parameters,
  columns,
}: TemporalUnitSetupOpts) {
  const card: Card = createMockCard({
    id: 3,
    name: "Single breakout",
    display: "table",
    result_metadata: columns,
  });
  const dashcard = createMockDashboardCard({
    id: 4,
    dashboard_id: 1,
    card_id: card.id,
    card,
  });
  const dashboard = createMockDashboard({
    id: 1,
    parameters,
    dashcards: [dashcard],
  });

  setupDatabasesEndpoints([SAMPLE_DATABASE]);
  setupCardEndpoints(SQL_CARD);
  setupCardQueryMetadataEndpoint(
    SQL_CARD,
    createMockCardQueryMetadata({ databases: [SAMPLE_DATABASE] }),
  );

  renderWithProviders(
    <MockDashboardContext dashboardId={dashboard.id} dashboard={dashboard}>
      <ClickBehaviorSidebar />
    </MockDashboardContext>,
    {
      storeInitialState: createMockState({
        entities: createMockEntitiesState({ databases: [SAMPLE_DATABASE] }),
        dashboard: createMockDashboardState({
          dashboardId: dashboard.id,
          dashboards: {
            [dashboard.id]: createMockStoreDashboard({
              ...dashboard,
              dashcards: [dashcard.id],
            }),
          },
          dashcards: { [dashcard.id]: dashcard },
          dashcardData: {
            [dashcard.id]: {
              [card.id]: createMockDataset({
                data: createMockDatasetData({
                  cols: columns,
                  rows: [],
                }),
              }),
            },
          },
          sidebar: {
            name: SIDEBAR_NAME.clickBehavior,
            props: { dashcardId: dashcard.id },
          },
        }),
      }),
    },
  );
}

async function pickColumnAndBehavior(
  column: string | RegExp,
  behavior: string,
) {
  await userEvent.click(await screen.findByText(column));
  await userEvent.click(await screen.findByText(behavior));
}

describe("ClickBehaviorSidebar > temporal unit parameters", () => {
  it.each(["Created At: Month", "Count"])(
    "should not offer a temporal unit filter as a target for the %s column",
    async (column) => {
      setupTemporalUnitDashboard({
        parameters: [TEMPORAL_UNIT_PARAMETER],
        columns: BREAKOUT_COLUMNS,
      });

      await pickColumnAndBehavior(column, "Update a dashboard filter");

      expect(
        await screen.findByText("No available targets"),
      ).toBeInTheDocument();
      expect(screen.queryByText("Time grouping")).not.toBeInTheDocument();
    },
  );

  it("should offer a temporal unit filter as a target for a text column, with the column as its source", async () => {
    setupTemporalUnitDashboard({
      parameters: [TEMPORAL_UNIT_PARAMETER],
      columns: WITH_UNIT_COLUMNS,
    });

    await pickColumnAndBehavior("UNIT", "Update a dashboard filter");

    const targets = await screen.findByTestId("unset-click-mappings");
    expect(screen.queryByText("No available targets")).not.toBeInTheDocument();
    await userEvent.click(
      within(targets).getByRole("button", { name: "Time grouping" }),
    );
    const listbox = await screen.findByRole("listbox");
    expect(within(listbox).getByText("UNIT")).toBeInTheDocument();
    expect(within(listbox).queryByText("Count")).not.toBeInTheDocument();
    expect(
      within(listbox).queryByText("Created At: Month"),
    ).not.toBeInTheDocument();
  });

  it.each([
    { parameters: [], listed: [], notListed: ["Time grouping", "Text"] },
    { parameters: [TEXT_PARAMETER], listed: ["Text"], notListed: [] },
  ])(
    "should list the columns and the dashboard filters ($listed) in the values to reference in a URL",
    async ({ parameters, listed, notListed }) => {
      setupTemporalUnitDashboard({ parameters, columns: [UNIT_COLUMN] });

      await pickColumnAndBehavior("UNIT", "Go to a custom destination");
      await userEvent.click(await screen.findByText("URL"));
      const modal = await screen.findByRole("dialog");
      await userEvent.click(
        within(modal).getByText("Values you can reference"),
      );

      const popover = await screen.findByRole("tree");
      expect(within(popover).getByText("UNIT")).toBeInTheDocument();
      listed.forEach((name) =>
        expect(within(popover).getByText(name)).toBeInTheDocument(),
      );
      notListed.forEach((name) =>
        expect(within(popover).queryByText(name)).not.toBeInTheDocument(),
      );
    },
  );

  describe("link to a saved SQL question", () => {
    beforeEach(() => {
      // The entity picker only renders the list rows that fit its measured size
      mockGetBoundingClientRect({ width: 1200, height: 800 });
    });

    afterEach(() => {
      jest.restoreAllMocks();
    });

    async function pickSqlQuestion() {
      await pickColumnAndBehavior("Count", "Go to a custom destination");
      await userEvent.click(await screen.findByText("Saved question"));
      const modal = await screen.findByRole("dialog");
      await userEvent.click(await within(modal).findByText(SQL_CARD.name));
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    }

    it("should not offer a temporal unit filter as a source for a text variable", async () => {
      setupQuestionPickerEndpoints();
      setupTemporalUnitDashboard({
        parameters: [TEMPORAL_UNIT_PARAMETER],
        columns: BREAKOUT_COLUMNS,
      });

      await pickSqlQuestion();

      expect(
        await screen.findByText(new RegExp(SQL_CARD.name)),
      ).toBeInTheDocument();
      expect(
        await screen.findByText("No available targets"),
      ).toBeInTheDocument();
      expect(screen.queryByText("Category")).not.toBeInTheDocument();
    });

    it("should offer a text filter, but not a temporal unit filter, as a source for a text variable", async () => {
      setupQuestionPickerEndpoints();
      setupTemporalUnitDashboard({
        parameters: [TEMPORAL_UNIT_PARAMETER, TEXT_PARAMETER],
        columns: BREAKOUT_COLUMNS,
      });

      await pickSqlQuestion();
      const targets = await screen.findByTestId("unset-click-mappings");
      await userEvent.click(
        within(targets).getByRole("button", { name: "Category" }),
      );

      const listbox = await screen.findByRole("listbox");
      expect(within(listbox).getByText("Text")).toBeInTheDocument();
      expect(
        within(listbox).queryByText("Time grouping"),
      ).not.toBeInTheDocument();
    });
  });
});
