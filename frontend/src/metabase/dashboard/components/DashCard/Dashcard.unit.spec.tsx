import { parse } from "url";

import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { createMockMetadata } from "__support__/metadata";
import {
  setupCardEndpoints,
  setupGoalSourceResultsEndpoint,
  setupLastDownloadFormatEndpoints,
  setupTimelinesEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockDashboardState, createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  act,
  getIcon,
  mockGetBoundingClientRect,
  queryIcon,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { deserializeCardFromUrl } from "metabase/common/utils/card";
import { fetchCardData } from "metabase/dashboard/actions/data-fetching";
import {
  MockDashboardContext,
  type MockDashboardContextProps,
} from "metabase/dashboard/context/mock-context";
import * as dashboardSelectors from "metabase/dashboard/selectors";
import { registerDashboardVisualizations } from "metabase/dashboard/visualizations/register";
import { mockIsEmbeddingSdk } from "metabase/embedding-sdk/mocks/config-mock";
import { reinitialize } from "metabase/plugins";
import { SERVER_ERROR_TYPES } from "metabase/utils/errors";
import { createSmallMultiplesSeries } from "metabase/visualizations/components/SmallMultiplesVisualization/test-utils";
import { registerVisualizations } from "metabase/visualizations/register";
import type { ClickActionsMode } from "metabase/visualizations/types";
import { loadVisualizationComponents } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import {
  type DashCardDataMap,
  DataPermissionValue,
  type Database,
  type DownloadPermission,
  type ParameterId,
  type ParameterValueOrArray,
  type TokenFeatures,
  type VisualizationDisplay,
} from "metabase-types/api";
import {
  createMockActionDashboardCard,
  createMockCard,
  createMockCategoryColumn,
  createMockColumn,
  createMockDashboard,
  createMockDashboardCard,
  createMockDataset,
  createMockDatasetData,
  createMockDatetimeColumn,
  createMockGoalSourceResults,
  createMockHeadingDashboardCard,
  createMockIFrameDashboardCard,
  createMockLinkDashboardCard,
  createMockNumericColumn,
  createMockParameter,
  createMockPlaceholderDashboardCard,
  createMockProductAnalysis,
  createMockTextDashboardCard,
  createMockTimeline,
  createMockTimelineEvent,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import {
  PRODUCTS,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import type { DashCardProps } from "./DashCard";
import { DashCard } from "./DashCard";

registerVisualizations();
registerDashboardVisualizations();

const ORDERS_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
);

const NATIVE_QUERY = Lib.toJsQuery(
  Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
    query: "SELECT * FROM ORDERS WHERE STATE = {{state}}",
    templateTags: { state: { type: "text" } },
  }),
);

const testDashboard = createMockDashboard();

const tableDashcard = createMockDashboardCard({
  card: createMockCard({
    name: "My Card",
    description: "This is a table card",
    display: "table",
  }),
});

const tableDashcardData = {
  [tableDashcard.id]: {
    [tableDashcard.card.id]: createMockDataset({
      data: createMockDatasetData({
        rows: [["Davy Crocket"], ["Daniel Boone"]],
      }),
      database_id: 1,
      context: "dashboard",
      running_time: 50,
      row_count: 2,
      status: "completed",
    }),
  },
};

const erroringDashcardData = {
  [tableDashcard.id]: {
    [tableDashcard.card.id]: createMockDataset({
      data: createMockDatasetData({
        rows: [],
        cols: [],
      }),
      database_id: 1,
      context: "dashboard",
      running_time: 50,
      row_count: 0,
      status: "error",
      error: {
        status: 400,
      },
    }),
  },
};

function setup({
  dashboard = testDashboard,
  dashcard = tableDashcard,
  dashcardData = tableDashcardData,
  isEditing,
  isEditingParameter = false,
  withMetadata = false,
  databases,
  parameterValues = {},
  editingParameterId,
  dashcardMenu,
  withTimelineEvents = false,
  navigateToNewCardFromDashboard = jest.fn(),
  clickActionMode,
  tokenFeatures,
  ...props
}: Partial<DashCardProps> &
  Pick<
    MockDashboardContextProps,
    | "dashcardMenu"
    | "isEditing"
    | "isEditingParameter"
    | "withTimelineEvents"
    | "navigateToNewCardFromDashboard"
    | "clickActionMode"
  > & {
    dashboard?: NonNullable<MockDashboardContextProps["dashboard"]>;
    dashcardData?: DashCardDataMap;
    withMetadata?: boolean;
    databases?: Database[];
    parameterValues?: Record<ParameterId, ParameterValueOrArray>;
    editingParameterId?: ParameterId;
    tokenFeatures?: Partial<TokenFeatures>;
  } = {}) {
  const onReplaceCard = jest.fn();

  const dashcardIds = (dashboard.dashcards ?? []).map(
    (dc: { id: number } | number) => (typeof dc === "number" ? dc : dc.id),
  );
  const baseDashboardState = createMockDashboardState({
    dashboardId: dashboard.id,
    dashboards: {
      [dashboard.id]: {
        ...dashboard,
        dashcards: dashcardIds.length > 0 ? dashcardIds : [dashcard.id],
      },
    },
    dashcardData,
    dashcards: {
      [dashcard.id]: dashcard,
    },
    parameterValues,
    ...(editingParameterId && {
      sidebar: {
        name: "editParameter",
        props: { parameterId: editingParameterId },
      },
    }),
  });

  const storeInitialState = createMockState({
    dashboard: baseDashboardState,
    ...(tokenFeatures && {
      settings: mockSettings({
        "token-features": createMockTokenFeatures(tokenFeatures),
      }),
    }),
    ...(databases && {
      entities: createMockEntitiesState({ databases }),
    }),
    ...(withMetadata && {
      entities: createMockEntitiesState({
        databases: [createSampleDatabase()],
      }),
    }),
  });

  const { store } = renderWithProviders(
    <MockDashboardContext
      dashboardId={dashboard.id}
      dashboard={dashboard}
      navigateToNewCardFromDashboard={navigateToNewCardFromDashboard}
      clickActionMode={clickActionMode}
      onChangeLocation={jest.fn()}
      downloadsEnabled={{ results: true }}
      slowCards={{}}
      isEditing={isEditing}
      isEditingParameter={isEditingParameter}
      dashcardMenu={dashcardMenu}
      withTimelineEvents={withTimelineEvents}
      reportAutoScrolledToDashcard={jest.fn()}
    >
      <DashCard
        dashcard={dashcard}
        gridItemWidth={4}
        totalNumGridCols={24}
        {...props}
        onReplaceCard={onReplaceCard}
        isTrashedOnRemove={false}
        onRemove={jest.fn()}
        markNewCardSeen={jest.fn()}
        onReplaceAllDashCardVisualizationSettings={jest.fn()}
        onUpdateVisualizationSettings={jest.fn()}
        showClickBehaviorSidebar={jest.fn()}
        autoScroll={false}
        onEditVisualization={jest.fn()}
      />
    </MockDashboardContext>,
    {
      storeInitialState,
    },
  );

  return { onReplaceCard, store };
}

describe("DashCard", () => {
  beforeAll(() => {
    mockGetBoundingClientRect();
  });

  beforeEach(() => {
    jest.useFakeTimers();
    setupLastDownloadFormatEndpoints();
  });

  afterEach(() => {
    jest.useRealTimers();
  });

  it("should show a dashcard title", async () => {
    setup();
    expect(await screen.findByText("My Card")).toBeVisible();
    // The visualization loads lazily, so let it finish before the test ends.
    await waitForLoaderToBeRemoved();
  });

  it("should show card's description in a tooltip", async () => {
    setup();
    expect(screen.queryByText("This is a table card")).not.toBeInTheDocument();
    const hoverPromise = userEvent.hover(getIcon("info"));
    expect(await screen.findByText("This is a table card")).toBeVisible();
    await hoverPromise;
  });

  it("should not show the info icon if a card doesn't have description", () => {
    setup({
      dashcard: createMockDashboardCard({
        card: createMockCard({ description: null }),
      }),
    });
    expect(queryIcon("info")).not.toBeInTheDocument();
  });

  it("should show a table card", () => {
    setup();
    act(() => {
      jest.runAllTimers();
    });

    // Scoping to visualization root because there can be other elements with the same text used for column widths measurements
    const visualizationRoot = screen.getByTestId("visualization-root");
    expect(within(visualizationRoot).getByText("My Card")).toBeVisible();
    expect(within(visualizationRoot).getByRole("grid")).toBeVisible();
    expect(within(visualizationRoot).getByText("NAME")).toBeVisible();
    expect(within(visualizationRoot).getByText("Davy Crocket")).toBeVisible();
    expect(within(visualizationRoot).getByText("Daniel Boone")).toBeVisible();
  });

  it("should show a card without small multiples as one chart", () => {
    setup();
    act(() => {
      jest.runAllTimers();
    });

    expect(screen.getByTestId("visualization-root")).toBeInTheDocument();
    expect(screen.queryByTestId("small-multiples")).not.toBeInTheDocument();
  });

  it("should show a chart per group for a card with small multiples", () => {
    const { card, data } = createSmallMultiplesSeries();
    const dashcard = createMockDashboardCard({ card });

    setup({
      dashcard,
      dashcardData: {
        [dashcard.id]: { [card.id]: createMockDataset({ data }) },
      },
    });
    act(() => {
      jest.runAllTimers();
    });

    expect(screen.getByTestId("small-multiples")).toBeInTheDocument();
    expect(screen.getByText("States by plan")).toBeInTheDocument();
  });

  it.each([true, false])(
    "shows the development watermark on a card only in development mode (development mode: %s)",
    async (isDevelopmentMode) => {
      setup({ tokenFeatures: { development_mode: isDevelopmentMode } });

      // the visualization loads lazily
      const visualizationRoot = await screen.findByTestId("visualization-root");
      expect(
        await within(visualizationRoot).findByText("Daniel Boone"),
      ).toBeVisible();
      expect(
        within(visualizationRoot).queryAllByTestId("development-watermark"),
      ).toHaveLength(isDevelopmentMode ? 1 : 0);
    },
  );

  describe("timeline event availability", () => {
    it.each([
      { name: "a supported chart", display: "line", eventsVisible: true },
      { name: "an unsupported chart", display: "table", eventsVisible: false },
    ] as const)(
      "shows the appropriate event controls for $name",
      async ({ display, eventsVisible }) => {
        const user = userEvent.setup({
          advanceTimers: jest.advanceTimersByTime,
        });
        const event = createMockTimelineEvent({
          id: 100,
          timeline_id: 10,
          timestamp: "2024-02-15T00:00:00Z",
        });
        setupTimelinesEndpoints([
          createMockTimeline({ id: 10, events: [event] }),
        ]);
        const card = createMockCard({
          name: "Bird sightings",
          display,
          visualization_settings: { "timeline.selected_timeline_ids": [10] },
        });
        const dashcard = createMockDashboardCard({ card });
        setup({
          dashcard,
          withTimelineEvents: true,
          dashcardData: {
            [dashcard.id]: {
              [card.id]: createMockDataset({
                data: createMockDatasetData({
                  cols: [
                    createMockDatetimeColumn({
                      name: "CREATED_AT",
                      unit: "month",
                    }),
                    createMockNumericColumn({ name: "count" }),
                  ],
                  rows: [
                    ["2024-01-01", 1],
                    ["2024-03-01", 2],
                  ],
                }),
              }),
            },
          },
        });

        expect(await screen.findByText("Bird sightings")).toBeVisible();
        const chart =
          display === "table"
            ? await screen.findByRole("grid")
            : await screen.findByTestId("chart-container");
        expect(chart).toBeInTheDocument();
        await user.click(screen.getByRole("button", { name: "More options" }));
        expect(await screen.findByText("Download results")).toBeInTheDocument();
        await waitFor(() =>
          expect({
            eventMenuItems: screen.queryAllByRole("menuitem", {
              name: "Events",
            }).length,
            eventBands: screen.queryAllByTestId("timeline-events-band").length,
          }).toEqual({
            eventMenuItems: eventsVisible ? 1 : 0,
            eventBands: eventsVisible ? 1 : 0,
          }),
        );
      },
    );

    const visualizerCard = createMockCard({
      id: 51,
      name: "Bird sightings",
      display: "line",
      visualization_settings: { "timeline.selected_timeline_ids": [10] },
    });

    const visualizerDashcard = createMockDashboardCard({
      id: 52,
      card_id: visualizerCard.id,
      card: visualizerCard,
      visualization_settings: {
        visualization: {
          display: "line",
          columnValuesMapping: {
            COLUMN_1: [
              {
                sourceId: `card:${visualizerCard.id}`,
                originalName: "CREATED_AT",
                name: "COLUMN_1",
              },
            ],
            COLUMN_2: [
              {
                sourceId: `card:${visualizerCard.id}`,
                originalName: "count",
                name: "COLUMN_2",
              },
            ],
          },
          settings: {
            "graph.dimensions": ["COLUMN_1"],
            "graph.metrics": ["COLUMN_2"],
          },
        },
      },
    });

    const visualizerDashcardData: DashCardDataMap = {
      [visualizerDashcard.id]: {
        [visualizerCard.id]: createMockDataset({
          data: createMockDatasetData({
            cols: [
              createMockDatetimeColumn({ name: "CREATED_AT", unit: "month" }),
              createMockNumericColumn({ name: "count" }),
            ],
            rows: [
              ["2024-01-01", 1],
              ["2024-03-01", 2],
            ],
          }),
        }),
      },
    };

    it.each([
      {
        name: "a text card",
        dashcard: createMockTextDashboardCard({ text: "Just a note" }),
        dashcardData: {},
        findRenderedCard: () => screen.findByText("Just a note"),
      },
      {
        name: "a link card",
        dashcard: createMockLinkDashboardCard({ url: "https://xkcd.com/327" }),
        dashcardData: {},
        findRenderedCard: () => screen.findByText("https://xkcd.com/327"),
      },
      {
        name: "an action card",
        dashcard: createMockActionDashboardCard(),
        dashcardData: {},
        findRenderedCard: () =>
          screen.findByTestId("action-button-full-container"),
      },
      {
        name: "a visualizer card",
        dashcard: visualizerDashcard,
        dashcardData: visualizerDashcardData,
        findRenderedCard: () => screen.findByTestId("chart-container"),
      },
    ])(
      "never shows event controls on $name",
      async ({ dashcard, dashcardData, findRenderedCard }) => {
        const user = userEvent.setup({
          advanceTimers: jest.advanceTimersByTime,
        });
        setupTimelinesEndpoints([
          createMockTimeline({
            id: 10,
            events: [
              createMockTimelineEvent({
                id: 100,
                timeline_id: 10,
                timestamp: "2024-02-15T00:00:00Z",
              }),
            ],
          }),
        ]);

        setup({ dashcard, dashcardData, withTimelineEvents: true });

        expect(await findRenderedCard()).toBeInTheDocument();

        const menuButton = screen.queryByRole("button", {
          name: "More options",
        });
        if (menuButton) {
          await user.click(menuButton);
          await screen.findByRole("menu");
        }

        expect(
          screen.queryByRole("menuitem", { name: "Events" }),
        ).not.toBeInTheDocument();
        expect(
          screen.queryByTestId("timeline-events-band"),
        ).not.toBeInTheDocument();
      },
    );
  });

  it.each([0, 200])(
    "should show a warning icon when the card query fails after %i ms",
    async (delay) => {
      jest.useRealTimers();
      const xrayDashboard = createMockDashboard({
        id: "/auto/dashboard/table/1",
      });
      const xrayDashcard = createMockDashboardCard({
        dashboard_id: xrayDashboard.id,
        card: createMockCard({ name: "My Card", dataset_query: ORDERS_QUERY }),
      });
      fetchMock.post(
        "path:/api/dataset",
        { status: 500, body: { message: "Query failed" } },
        { delay },
      );
      const { store } = setup({
        dashboard: xrayDashboard,
        dashcard: xrayDashcard,
        dashcardData: {},
      });

      await act(() =>
        store.dispatch(
          fetchCardData(xrayDashcard.card, xrayDashcard, { reload: true }),
        ),
      );

      expect(await screen.findByText("My Card")).toBeVisible();
      const warningIcon = getIcon("warning");
      expect(warningIcon).toBeVisible();
      // jsdom has no layout, so check the rendered SVG size to catch a zero-sized icon
      expect(Number(warningIcon.getAttribute("width"))).toBeGreaterThan(0);
      expect(Number(warningIcon.getAttribute("height"))).toBeGreaterThan(0);
    },
  );

  it("should show a text card", () => {
    const textCard = createMockTextDashboardCard({ text: "Hello, world!" });
    setup({
      dashboard: {
        ...testDashboard,
        dashcards: [textCard],
      },
      dashcard: textCard,
      dashcardData: {},
    });
    expect(screen.getByText("Hello, world!")).toBeVisible();
  });

  it("should show a heading card", () => {
    const textCard = createMockHeadingDashboardCard({
      text: "What a cool section",
    });
    setup({
      dashboard: {
        ...testDashboard,
        dashcards: [textCard],
      },
      dashcard: textCard,
      dashcardData: {},
    });
    expect(screen.getByText("What a cool section")).toBeVisible();
  });

  it("should not display the ellipsis menu for dashboards whose dashcardMenu is null (i.e. for X-rays - metabase#33637)", () => {
    setup({ dashcardMenu: null });
    expect(queryIcon("ellipsis")).not.toBeInTheDocument();
  });

  it("should not display the 'Download results' action when dashcard query is running", () => {
    setup({ dashcardData: {} });
    // in this case the dashcard menu would be empty so it's not rendered at all
    expect(queryIcon("ellipsis")).not.toBeInTheDocument();
  });

  it("should not display the 'Download results' action when dashcard menu options are empty (like when dashcard query is running in public/embedded dashboards)", () => {
    setup({
      dashcardMenu: {
        withDownloads: false,
        withEditLink: false,
        customItems: [],
      },
      dashcardData: {},
    });
    // in this case the dashcard menu would be empty so it's not rendered at all
    expect(queryIcon("ellipsis")).not.toBeInTheDocument();
  });

  it("should show a link card", () => {
    const linkCard = createMockLinkDashboardCard({
      url: "https://xkcd.com/327",
    });
    setup({
      dashboard: {
        ...testDashboard,
        dashcards: [linkCard],
      },
      dashcard: linkCard,
      dashcardData: {},
    });
    expect(screen.getByText("https://xkcd.com/327")).toBeVisible();
  });

  it("should not show a 'replace card' action", () => {
    setup({ isEditing: false });
    expect(screen.queryByLabelText("Replace")).not.toBeInTheDocument();
  });

  const permissionDeniedDataset = createMockDataset({
    error: { status: 403 },
    error_type: SERVER_ERROR_TYPES.missingPermissions,
  });

  it("should show the permission-denied message on a visualizer dashcard the user cannot read", () => {
    const visualizerDashcard = createMockDashboardCard({
      card: createMockCard({
        name: "Private Card",
        display: "table",
      }),
      visualization_settings: {
        visualization: {
          display: "table",
          columns: [],
          columnValuesMapping: {
            COLUMN_1: [
              {
                sourceId: `card:${tableDashcard.card.id}`,
                originalName: "SUBTOTAL",
                name: "COLUMN_1",
              },
            ],
          },
          settings: {},
        },
      },
    });
    const permissionDeniedData: DashCardDataMap = {
      [visualizerDashcard.id]: {
        [visualizerDashcard.card.id]: permissionDeniedDataset,
      },
    };

    setup({
      dashboard: {
        ...testDashboard,
        dashcards: [visualizerDashcard],
      },
      dashcard: visualizerDashcard,
      dashcardData: permissionDeniedData,
    });

    expect(
      screen.getByText("Sorry, you don't have permission to see this card."),
    ).toBeVisible();
    expect(
      screen.queryByText(/Some columns are missing/),
    ).not.toBeInTheDocument();
  });

  it("should show the permission-denied message on a multi-source visualizer dashcard when any source is denied", () => {
    const allowedSourceCardId = 9000;
    const deniedSourceCardId = 9001;
    const visualizerDashcard = createMockDashboardCard({
      card: createMockCard({
        id: allowedSourceCardId,
        name: "Public Source",
        display: "table",
      }),
      series: [
        createMockCard({
          id: deniedSourceCardId,
          name: "Private Source",
          display: "table",
        }),
      ],
      visualization_settings: {
        visualization: {
          display: "table",
          columns: [],
          columnValuesMapping: {
            COLUMN_1: [
              {
                sourceId: `card:${deniedSourceCardId}`,
                originalName: "SUBTOTAL",
                name: "COLUMN_1",
              },
            ],
          },
          settings: {},
        },
      },
    });
    const mixedAccessData: DashCardDataMap = {
      [visualizerDashcard.id]: {
        [allowedSourceCardId]: createMockDataset(),
        [deniedSourceCardId]: permissionDeniedDataset,
      },
    };

    setup({
      dashboard: {
        ...testDashboard,
        dashcards: [visualizerDashcard],
      },
      dashcard: visualizerDashcard,
      dashcardData: mixedAccessData,
    });

    expect(
      screen.getByText("Sorry, you don't have permission to see this card."),
    ).toBeVisible();
    expect(
      screen.queryByText(/Some columns are missing/),
    ).not.toBeInTheDocument();
  });

  it("should include dashboard filters when downloading a multi-source visualizer dashcard as xlsx (#71638)", async () => {
    const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
    const firstCard = createMockCard({
      id: 49,
      name: "Analytic Events, Count 1",
      display: "line",
    });
    const secondCard = createMockCard({
      id: 115,
      name: "Analytic Events, Count 2",
      display: "line",
    });
    const dashboardParameter = createMockParameter({
      id: "ae55857f",
      name: "Date 1",
      slug: "date_1",
      type: "date/all-options",
      value: "2022-05-01~",
      target: [
        "dimension",
        ["field", "TIMESTAMP", { "base-type": "type/DateTime" }],
        { "stage-number": 1 },
      ],
    });
    const visualizerDashcard = createMockDashboardCard({
      card_id: firstCard.id,
      card: firstCard,
      series: [secondCard],
      visualization_settings: {
        visualization: {
          display: "line",
          columnValuesMapping: {
            COLUMN_1: [
              {
                sourceId: `card:${firstCard.id}`,
                originalName: "TIMESTAMP",
                name: "COLUMN_1",
              },
            ],
            COLUMN_2: [
              {
                sourceId: `card:${firstCard.id}`,
                originalName: "count",
                name: "COLUMN_2",
              },
            ],
            COLUMN_3: [
              {
                sourceId: `card:${secondCard.id}`,
                originalName: "count",
                name: "COLUMN_3",
              },
            ],
            COLUMN_4: [
              {
                sourceId: `card:${secondCard.id}`,
                originalName: "TIMESTAMP",
                name: "COLUMN_4",
              },
            ],
          },
          settings: {
            "graph.x_axis.scale": "timeseries",
            "graph.dimensions": ["COLUMN_1", "COLUMN_4"],
            "graph.metrics": ["COLUMN_2", "COLUMN_3"],
          },
        },
      },
    });
    const datasetData = {
      cols: [
        createMockColumn({ name: "TIMESTAMP", display_name: "Timestamp" }),
        createMockColumn({ name: "count", display_name: "Count" }),
      ],
      rows: [["2022-05-02T00:00:00-03:00", 545]],
    };
    const dashboard = createMockDashboard({
      dashcards: [visualizerDashcard],
      parameters: [dashboardParameter],
    });
    const downloadPath = `path:/api/dashboard/${dashboard.id}/dashcard/${visualizerDashcard.id}/card/${firstCard.id}/query/xlsx`;
    fetchMock.post(downloadPath, {
      status: 200,
      body: "",
      headers: {
        "Content-Disposition": 'attachment; filename="results.xlsx"',
      },
    });

    setup({
      dashboard,
      dashcard: visualizerDashcard,
      dashcardData: {
        [visualizerDashcard.id]: {
          [firstCard.id]: createMockDataset({
            data: datasetData,
            json_query: {
              ...ORDERS_QUERY,
              parameters: [dashboardParameter],
            },
            status: "completed",
          }),
          [secondCard.id]: createMockDataset({
            data: datasetData,
            status: "completed",
          }),
        },
      },
    });

    await user.click(getIcon("ellipsis"));
    await user.click(await screen.findByText("Download results"));
    await user.click(await screen.findByRole("radio", { name: ".xlsx" }));
    await user.click(screen.getByTestId("download-results-button"));

    await waitFor(() => {
      expect(fetchMock.callHistory.calls(downloadPath)).toHaveLength(1);
    });

    const call = fetchMock.callHistory.lastCall(downloadPath);
    const body = new URLSearchParams(await call?.request?.text());
    expect(JSON.parse(body.get("parameters") ?? "[]")).toEqual([
      dashboardParameter,
    ]);
  });

  it("should link legend items to their own question with dashboard filters applied (metabase#83401)", async () => {
    const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
    const database = createSampleDatabase();
    const metadataProvider = Lib.metadataProvider(
      SAMPLE_DB_ID,
      createMockMetadata({ databases: [database] }),
    );
    const productsQuery = Lib.toJsQuery(
      Lib.createTestQuery(metadataProvider, {
        stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
      }),
    );
    const firstCard = createMockCard({
      id: 1,
      name: "Card 1",
      display: "bar",
      dataset_query: productsQuery,
    });
    const secondCard = createMockCard({
      id: 2,
      name: "Card 2",
      display: "bar",
      dataset_query: productsQuery,
    });
    const parameter = createMockParameter({ id: "category", type: "category" });
    // Only the second card is filtered, so the link only gets the filter when
    // it's built from that card.
    const dashcard = createMockDashboardCard({
      card_id: firstCard.id,
      card: firstCard,
      series: [secondCard],
      parameter_mappings: [
        {
          parameter_id: parameter.id,
          card_id: secondCard.id,
          target: ["dimension", ["field", PRODUCTS.CATEGORY, null]],
        },
      ],
    });
    const dataset = createMockDataset({
      data: createMockDatasetData({
        cols: [
          createMockCategoryColumn({ name: "CATEGORY" }),
          createMockNumericColumn({ name: "count" }),
        ],
        rows: [["Gizmo", 1]],
      }),
    });

    setup({
      dashboard: createMockDashboard({
        dashcards: [dashcard],
        parameters: [parameter],
      }),
      dashcard,
      dashcardData: {
        [dashcard.id]: { [firstCard.id]: dataset, [secondCard.id]: dataset },
      },
      databases: [database],
      parameterValues: { [parameter.id]: "Gizmo" },
    });

    const legend = await screen.findByLabelText("Legend");
    await user.hover(within(legend).getByText("Card 2"));

    const href = within(legend)
      .getByRole("link", { name: "Card 2" })
      .getAttribute("href");
    const { hash } = parse(href ?? "");
    const linkedQuestion = new Question(
      hash ? deserializeCardFromUrl(hash) : undefined,
      createMockMetadata(),
    );
    expect(linkedQuestion.card().original_card_id).toBe(secondCard.id);
    expect(Lib.filters(linkedQuestion.query(), -1)).toHaveLength(1);
  });

  describe("title link", () => {
    const createdAtColumn = createMockDatetimeColumn({
      name: "CREATED_AT",
      display_name: "Created At",
      unit: "month",
    });
    const countColumn = createMockNumericColumn({
      name: "count",
      display_name: "Count",
      semantic_type: "type/Quantity",
    });

    it.each([
      { display: "line", name: "Line chart", slug: "line-chart" },
      { display: "row", name: "Row chart", slug: "row-chart" },
      { display: "funnel", name: "Funnel chart", slug: "funnel-chart" },
    ] satisfies {
      display: VisualizationDisplay;
      name: string;
      slug: string;
    }[])(
      "should keep the $display chart title a placeholder link until it is focused",
      async ({ display, name, slug }) => {
        const card = createMockCard({
          id: 7,
          name,
          display,
          dataset_query: ORDERS_QUERY,
        });
        const dashcard = createMockDashboardCard({ card_id: card.id, card });
        const dataset = createMockDataset({
          data: createMockDatasetData({
            cols: [createdAtColumn, countColumn],
            rows: [
              ["2025-01-01T00:00:00Z", 10],
              ["2025-02-01T00:00:00Z", 20],
            ],
          }),
        });

        setup({
          dashboard: createMockDashboard({ dashcards: [dashcard] }),
          dashcard,
          dashcardData: { [dashcard.id]: { [card.id]: dataset } },
          withMetadata: true,
        });

        const getTitle = () => screen.getByRole("link", { name });
        await waitFor(() => expect(getTitle()).toHaveAttribute("href", "#"));

        act(() => getTitle().focus());
        expect(getTitle()).toHaveAttribute("href", `/question/7-${slug}`);
      },
    );

    describe("of a product analysis", () => {
      const card = createMockCard({
        id: 7,
        name: "Weekly habit",
        display: "line",
        type: "product-analysis",
        product_analysis: createMockProductAnalysis(),
        dataset_query: ORDERS_QUERY,
      });
      const dashcard = createMockDashboardCard({ card_id: card.id, card });
      const dataset = createMockDataset({
        data: createMockDatasetData({
          cols: [createdAtColumn, countColumn],
          rows: [["2025-01-01T00:00:00Z", 10]],
        }),
      });

      const setupAnalysis = () => {
        const navigateToNewCardFromDashboard = jest.fn();
        setup({
          dashboard: createMockDashboard({ dashcards: [dashcard] }),
          dashcard,
          dashcardData: { [dashcard.id]: { [card.id]: dataset } },
          withMetadata: true,
          navigateToNewCardFromDashboard,
        });
        return { navigateToNewCardFromDashboard };
      };

      afterEach(() => mockIsEmbeddingSdk(false));

      it("should link the title to its analysis page", async () => {
        setupAnalysis();

        const getTitle = () =>
          screen.getByRole("link", { name: "Weekly habit" });
        await waitFor(() => expect(getTitle()).toHaveAttribute("href", "#"));

        act(() => getTitle().focus());
        expect(getTitle()).toHaveAttribute(
          "href",
          "/product-analysis/7-weekly-habit",
        );
      });

      it("should not open the analysis from its title in the SDK", async () => {
        await mockIsEmbeddingSdk();
        const user = userEvent.setup({
          advanceTimers: jest.advanceTimersByTime,
        });
        const { navigateToNewCardFromDashboard } = setupAnalysis();

        await user.click(await screen.findByText("Weekly habit"));

        expect(
          screen.queryByRole("link", { name: "Weekly habit" }),
        ).not.toBeInTheDocument();
        expect(navigateToNewCardFromDashboard).not.toHaveBeenCalled();
      });
    });

    it("should keep the map title a placeholder link until it is hovered", async () => {
      const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
      const card = createMockCard({
        id: 10,
        name: "Map chart",
        display: "map",
        dataset_query: ORDERS_QUERY,
      });
      const dashcard = createMockDashboardCard({ card_id: card.id, card });
      const dataset = createMockDataset({
        data: createMockDatasetData({
          cols: [
            createMockNumericColumn({
              name: "LATITUDE",
              semantic_type: "type/Latitude",
            }),
            createMockNumericColumn({
              name: "LONGITUDE",
              semantic_type: "type/Longitude",
            }),
          ],
          rows: [[40.7, -74]],
        }),
      });

      setup({
        dashboard: createMockDashboard({ dashcards: [dashcard] }),
        dashcard,
        dashcardData: { [dashcard.id]: { [card.id]: dataset } },
        withMetadata: true,
      });

      const getTitle = () => screen.getByRole("link", { name: "Map chart" });
      await waitFor(() => expect(getTitle()).toHaveAttribute("href", "#"));

      await user.hover(getTitle());
      expect(getTitle()).toHaveAttribute("href", "/question/10-map-chart");
    });

    it("should keep the funnel chart title a placeholder link until it is hovered", async () => {
      const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
      const card = createMockCard({
        id: 8,
        name: "Funnel chart",
        display: "funnel",
        dataset_query: ORDERS_QUERY,
      });
      const dashcard = createMockDashboardCard({ card_id: card.id, card });
      const dataset = createMockDataset({
        data: createMockDatasetData({
          cols: [createMockCategoryColumn({ name: "SOURCE" }), countColumn],
          rows: [
            ["Affiliate", 10],
            ["Facebook", 5],
          ],
        }),
      });

      setup({
        dashboard: createMockDashboard({ dashcards: [dashcard] }),
        dashcard,
        dashcardData: { [dashcard.id]: { [card.id]: dataset } },
        withMetadata: true,
      });

      const getTitle = () => screen.getByRole("link", { name: "Funnel chart" });
      await waitFor(() => expect(getTitle()).toHaveAttribute("href", "#"));

      await user.hover(getTitle());
      expect(getTitle()).toHaveAttribute("href", "/question/8-funnel-chart");
    });

    it("should open the dashcard's own card, not a breakout series, when the title is clicked (metabase#42165)", async () => {
      const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
      const navigateToNewCardFromDashboard = jest.fn();
      const card = createMockCard({
        id: 9,
        name: "fooBarQuestion",
        display: "bar",
        dataset_query: ORDERS_QUERY,
      });
      const dashcard = createMockDashboardCard({ card_id: card.id, card });
      const dataset = createMockDataset({
        data: createMockDatasetData({
          cols: [
            createMockCategoryColumn({
              name: "SOURCE",
              display_name: "Source",
            }),
            createdAtColumn,
            countColumn,
          ],
          rows: [
            ["Affiliate", "2025-01-01T00:00:00Z", 10],
            ["Facebook", "2025-01-01T00:00:00Z", 5],
            ["Google", "2025-01-01T00:00:00Z", 7],
            ["Organic", "2025-01-01T00:00:00Z", 3],
            ["Twitter", "2025-01-01T00:00:00Z", 2],
            ["Affiliate", "2025-02-01T00:00:00Z", 7],
            ["Facebook", "2025-02-01T00:00:00Z", 3],
            ["Google", "2025-02-01T00:00:00Z", 4],
            ["Organic", "2025-02-01T00:00:00Z", 2],
            ["Twitter", "2025-02-01T00:00:00Z", 1],
          ],
        }),
      });

      setup({
        dashboard: createMockDashboard({ dashcards: [dashcard] }),
        dashcard,
        dashcardData: { [dashcard.id]: { [card.id]: dataset } },
        withMetadata: true,
        navigateToNewCardFromDashboard,
      });

      const legend = await screen.findByLabelText("Legend");
      const legendItems = within(legend).getAllByTestId("legend-item");
      expect(legendItems).toHaveLength(5);
      expect(legendItems[0]).toHaveTextContent("Affiliate");

      await user.click(screen.getByRole("link", { name: "fooBarQuestion" }));

      expect(navigateToNewCardFromDashboard).toHaveBeenCalledTimes(1);
      expect(navigateToNewCardFromDashboard).toHaveBeenCalledWith(
        expect.objectContaining({
          nextCard: expect.objectContaining({
            id: card.id,
            name: "fooBarQuestion",
          }),
        }),
      );
    });
  });

  it.each(["line", "table"] as const)(
    "should show the dashcard menu when a %s card has an empty title (metabase#46897, metabase#36788)",
    async (display) => {
      const user = userEvent.setup({
        advanceTimers: jest.advanceTimersByTime,
      });
      const card = createMockCard({
        name: "The lineest of all lines",
        display,
        dataset_query: ORDERS_QUERY,
      });
      const dashcard = createMockDashboardCard({
        card_id: card.id,
        card,
        visualization_settings: { "card.title": "" },
      });
      setup({
        dashboard: { ...testDashboard, dashcards: [dashcard] },
        dashcard,
        dashcardData: {
          [dashcard.id]: {
            [card.id]: createMockDataset({
              data: createMockDatasetData({
                cols: [
                  createMockDatetimeColumn({ name: "CREATED_AT" }),
                  createMockNumericColumn({ name: "count" }),
                ],
                rows: [
                  ["2024-01-01T00:00:00Z", 1],
                  ["2024-02-01T00:00:00Z", 2],
                ],
              }),
            }),
          },
        },
        withMetadata: true,
      });

      await user.click(getIcon("ellipsis"));

      expect(await screen.findByText("Edit question")).toBeInTheDocument();
      expect(screen.getByText("Download results")).toBeInTheDocument();
      expect(screen.queryByText(card.name)).not.toBeInTheDocument();
    },
  );

  describe("click actions of a product analysis", () => {
    beforeAll(() => loadVisualizationComponents(["scalar"]));

    afterEach(() => mockIsEmbeddingSdk(false));

    it("should show click actions in the SDK, though the analysis can't be opened", async () => {
      await mockIsEmbeddingSdk();
      const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
      const card = createMockCard({
        id: 7,
        name: "Weekly habit",
        display: "scalar",
        type: "product-analysis",
        product_analysis: createMockProductAnalysis(),
        dataset_query: ORDERS_QUERY,
      });
      const dashcard = createMockDashboardCard({ card_id: card.id, card });
      const dataset = createMockDataset({
        data: createMockDatasetData({
          cols: [createMockNumericColumn({ name: "count" })],
          rows: [[10]],
        }),
      });
      const clickActionMode: ClickActionsMode = {
        actionsForClick: () => [
          {
            name: "host-action",
            title: "Host action",
            section: "custom",
            buttonType: "horizontal",
            type: "custom",
          },
        ],
      };

      setup({
        dashboard: createMockDashboard({ dashcards: [dashcard] }),
        dashcard,
        dashcardData: { [dashcard.id]: { [card.id]: dataset } },
        withMetadata: true,
        clickActionMode,
      });
      await user.click(await screen.findByTestId("scalar-value"));

      expect(await screen.findByText("Host action")).toBeInTheDocument();
    });
  });

  describe("visualizer dashcard download permissions", () => {
    const sourceCard = createMockCard({
      id: 42,
      name: "Products by Category",
      display: "table",
      dataset_query: ORDERS_QUERY,
    });
    const visualizerDashcard = createMockDashboardCard({
      card_id: sourceCard.id,
      card: sourceCard,
      visualization_settings: {
        visualization: {
          display: "bar",
          columnValuesMapping: {
            COLUMN_1: [
              {
                sourceId: `card:${sourceCard.id}`,
                originalName: "CATEGORY",
                name: "COLUMN_1",
              },
            ],
            COLUMN_2: [
              {
                sourceId: `card:${sourceCard.id}`,
                originalName: "count",
                name: "COLUMN_2",
              },
            ],
          },
          settings: {
            "graph.dimensions": ["COLUMN_1"],
            "graph.metrics": ["COLUMN_2"],
          },
        },
      },
    });

    function setupWithDownloadPermission(downloadPerms: DownloadPermission) {
      mockSettings({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
      });
      setupEnterpriseOnlyPlugin("feature_level_permissions");

      setup({
        dashboard: {
          ...testDashboard,
          dashcards: [visualizerDashcard],
        },
        dashcard: visualizerDashcard,
        dashcardData: {
          [visualizerDashcard.id]: {
            [sourceCard.id]: createMockDataset({
              data: createMockDatasetData({
                cols: [
                  createMockColumn({
                    name: "CATEGORY",
                    display_name: "Category",
                  }),
                  createMockColumn({
                    name: "count",
                    display_name: "Count",
                    base_type: "type/Integer",
                  }),
                ],
                rows: [["Gadget", 53]],
                download_perms: downloadPerms,
              }),
              status: "completed",
            }),
          },
        },
        withMetadata: true,
      });
    }

    afterEach(() => {
      reinitialize();
    });

    it("should not render the dashcard menu when the source card cannot be downloaded (#64333)", async () => {
      setupWithDownloadPermission(DataPermissionValue.NONE);

      expect(
        await screen.findByText("Products by Category"),
      ).toBeInTheDocument();
      expect(screen.queryByTestId("dashcard-menu")).not.toBeInTheDocument();
    });

    it("should offer downloading results when the source card can be downloaded", async () => {
      const user = userEvent.setup({
        advanceTimers: jest.advanceTimersByTime,
      });
      setupWithDownloadPermission(DataPermissionValue.FULL);

      await user.click(getIcon("ellipsis"));

      expect(await screen.findByText("Download results")).toBeInTheDocument();
    });
  });

  describe("question dashcard download permissions", () => {
    const ordersDashcard = createMockDashboardCard({
      id: 31,
      card: createMockCard({
        id: 32,
        name: "Orders",
        display: "table",
        can_write: true,
        dataset_query: ORDERS_QUERY,
      }),
    });

    function setupWithDownloadPermission(downloadPerms: DownloadPermission) {
      mockSettings({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
      });
      setupEnterpriseOnlyPlugin("feature_level_permissions");

      setup({
        dashboard: { ...testDashboard, dashcards: [ordersDashcard] },
        dashcard: ordersDashcard,
        dashcardData: {
          [ordersDashcard.id]: {
            [ordersDashcard.card.id]: createMockDataset({
              data: createMockDatasetData({
                rows: [["Davy Crocket"], ["Daniel Boone"]],
                download_perms: downloadPerms,
              }),
              status: "completed",
            }),
          },
        },
        withMetadata: true,
      });
    }

    afterEach(() => {
      reinitialize();
    });

    it("should not offer downloading results when the user has no download permission", async () => {
      const user = userEvent.setup({
        advanceTimers: jest.advanceTimersByTime,
      });
      setupWithDownloadPermission(DataPermissionValue.NONE);

      await user.click(getIcon("ellipsis"));

      expect(await screen.findByText("Edit question")).toBeInTheDocument();
      expect(screen.queryByText("Download results")).not.toBeInTheDocument();
    });

    it.each<DownloadPermission>([
      DataPermissionValue.LIMITED,
      DataPermissionValue.FULL,
    ])(
      "should offer downloading results when the download permission is %s",
      async (downloadPerms) => {
        const user = userEvent.setup({
          advanceTimers: jest.advanceTimersByTime,
        });
        setupWithDownloadPermission(downloadPerms);

        await user.click(getIcon("ellipsis"));

        expect(await screen.findByText("Edit question")).toBeInTheDocument();
        expect(screen.getByText("Download results")).toBeInTheDocument();
      },
    );
  });

  describe("official collection badge", () => {
    const officialDashcard = createMockDashboardCard({
      id: 21,
      collection_authority_level: "official",
      card: createMockCard({
        id: 22,
        name: "Official Question",
        display: "table",
      }),
    });

    const setupOfficial = ({
      hasFeature,
      dashboardAuthorityLevel = null,
    }: {
      hasFeature: boolean;
      dashboardAuthorityLevel?: "official" | null;
    }) => {
      mockSettings({
        "token-features": createMockTokenFeatures({
          official_collections: hasFeature,
        }),
      });
      setupEnterpriseOnlyPlugin("official_collections");

      setup({
        dashboard: createMockDashboard({
          name: "Regular Dashboard",
          collection_authority_level: dashboardAuthorityLevel,
          dashcards: [officialDashcard],
        }),
        dashcard: officialDashcard,
        dashcardData: {
          [officialDashcard.id]: {
            [officialDashcard.card.id]:
              tableDashcardData[tableDashcard.id][tableDashcard.card.id],
          },
        },
      });
    };

    afterEach(() => {
      reinitialize();
    });

    it("shows the official badge on a question from an official collection in a regular dashboard", async () => {
      setupOfficial({ hasFeature: true });

      const caption = await screen.findByTestId("legend-caption");
      // The visualization loads lazily, so let it finish before asserting.
      await waitForLoaderToBeRemoved();
      expect(
        within(caption).getByText("Official Question"),
      ).toBeInTheDocument();
      expect(
        within(caption).getByLabelText("official_collection icon"),
      ).toBeInTheDocument();
    });

    it("does not show the official badge when the dashboard is official too", async () => {
      setupOfficial({ hasFeature: true, dashboardAuthorityLevel: "official" });

      const caption = await screen.findByTestId("legend-caption");
      // The visualization loads lazily, so let it finish before asserting.
      await waitForLoaderToBeRemoved();
      expect(
        within(caption).getByText("Official Question"),
      ).toBeInTheDocument();
      expect(queryIcon("official_collection")).not.toBeInTheDocument();
    });

    it("does not show the official badge without the official_collections feature", async () => {
      setupOfficial({ hasFeature: false });

      const caption = await screen.findByTestId("legend-caption");
      // The visualization loads lazily, so let it finish before asserting.
      await waitForLoaderToBeRemoved();
      expect(
        within(caption).getByText("Official Question"),
      ).toBeInTheDocument();
      expect(queryIcon("official_collection")).not.toBeInTheDocument();
    });
  });

  describe("edit mode", () => {
    it("should not show the info icon", () => {
      setup({ isEditing: true });
      expect(queryIcon("info")).not.toBeInTheDocument();
    });

    it("should show a 'replace card' action", async () => {
      setup({ isEditing: true });
      expect(screen.getByLabelText("Replace")).toBeInTheDocument();
    });

    it("should show the iframe preview and actions panel after clicking Done", async () => {
      const user = userEvent.setup({
        advanceTimers: jest.advanceTimersByTime,
      });
      const dashcard = createMockIFrameDashboardCard({ justAdded: true });
      setup({
        dashboard: { ...testDashboard, dashcards: [dashcard] },
        dashcard,
        dashcardData: {},
        isEditing: true,
      });

      expect(
        screen.queryByTestId("dashboardcard-actions-panel"),
      ).not.toBeInTheDocument();

      await user.click(screen.getByRole("button", { name: "Done" }));

      expect(screen.getByTestId("iframe-visualization")).toHaveAttribute(
        "src",
        "https://example.com",
      );
      expect(screen.queryByTestId("iframe-card-input")).not.toBeInTheDocument();
      expect(
        screen.getByTestId("dashboardcard-actions-panel"),
      ).toBeInTheDocument();
    });

    it("should not show the chevron icon (VIZ-1111)", () => {
      setup({
        isEditing: true,
        dashcard: createMockDashboardCard({
          series: [
            createMockCard({
              id: 115,
              display: "line",
              visualization_settings: {
                "graph.x_axis.scale": "timeseries",
                "graph.dimensions": ["CREATED_AT"],
                "graph.metrics": ["avg"],
              },
            }),
          ],
          card: createMockCard({
            name: "Hello I'm a card",
            type: "question",
            id: 49,
          }),
          visualization_settings: {
            visualization: {
              display: "line",
              columnValuesMapping: {
                COLUMN_1: [
                  {
                    sourceId: "card:49",
                    originalName: "DATE_RECEIVED",
                    name: "COLUMN_1",
                  },
                ],
                COLUMN_2: [
                  {
                    sourceId: "card:49",
                    originalName: "avg",
                    name: "COLUMN_2",
                  },
                ],
                COLUMN_3: [
                  {
                    sourceId: "card:115",
                    originalName: "avg",
                    name: "COLUMN_3",
                  },
                ],
                COLUMN_4: [
                  {
                    sourceId: "card:115",
                    originalName: "CREATED_AT",
                    name: "COLUMN_4",
                  },
                ],
              },
              settings: {
                "graph.x_axis.scale": "timeseries",
                "graph.dimensions": ["COLUMN_1", "COLUMN_4"],
                "graph.metrics": ["COLUMN_2", "COLUMN_3"],
                "card.title": "Oh my, another card",
              },
            },
          },
          dashboard_id: 21,
        }),
      });

      expect(queryIcon("chevrondown")).not.toBeInTheDocument();
    });

    it("should hide the actions that need query results while the card is loading (metabase#21830)", () => {
      setup({ isEditing: true, dashcardData: {} });

      expect(getIcon("close")).toBeInTheDocument();
      expect(screen.queryByLabelText("Click behavior")).not.toBeInTheDocument();
      expect(
        screen.queryByLabelText("Show visualization options"),
      ).not.toBeInTheDocument();
    });

    it("should show the actions that need query results once the card has loaded (metabase#21830)", () => {
      setup({ isEditing: true });

      expect(getIcon("close")).toBeInTheDocument();
      expect(screen.getByLabelText("Click behavior")).toBeInTheDocument();
      expect(
        screen.getByLabelText("Show visualization options"),
      ).toBeInTheDocument();
    });

    describe("dynamic goals", () => {
      beforeAll(() => loadVisualizationComponents(["progress"]));

      it("reuses the dashcard's goal source results in the visualization options preview", async () => {
        const user = userEvent.setup({
          advanceTimers: jest.advanceTimersByTime,
        });
        setupCardEndpoints(createMockCard({ id: 9, name: "Goal source" }));
        setupGoalSourceResultsEndpoint(
          createMockGoalSourceResults({ id: 9, value: 250 }),
        );
        const progressDashcard = createMockDashboardCard({
          card: createMockCard({
            display: "progress",
            visualization_settings: {
              "progress.goal": { type: "card", id: 9, column: "goal" },
            },
          }),
        });
        setup({
          dashboard: { ...testDashboard, dashcards: [progressDashcard] },
          dashcard: progressDashcard,
          dashcardData: {
            [progressDashcard.id]: {
              [progressDashcard.card.id]: createMockDataset({
                data: createMockDatasetData({
                  cols: [createMockNumericColumn({ name: "count" })],
                  rows: [[50]],
                }),
              }),
            },
          },
          isEditing: true,
        });
        expect(await screen.findByText("Goal 250")).toBeInTheDocument();

        await user.click(screen.getByLabelText("Show visualization options"));

        await screen.findByTestId("chartsettings-sidebar");
        expect(await screen.findAllByText("Goal 250")).toHaveLength(2);
        await user.hover(screen.getByLabelText("Change value source"));
        expect(
          await screen.findByText("Goal source → goal"),
        ).toBeInTheDocument();
        const goalSourceCalls = fetchMock.callHistory.calls(
          "path:/api/dynamic-goal/values",
        );
        expect(goalSourceCalls).toHaveLength(1);
        expect(await goalSourceCalls[0].request?.json()).toEqual({
          sources: [{ type: "card", id: 9 }],
          dashboard_id: testDashboard.id,
        });
      });
    });

    it("should show visualization options, but no visualizer or edit actions, for text cards", async () => {
      const user = userEvent.setup({
        advanceTimers: jest.advanceTimersByTime,
      });
      const textCard = createMockTextDashboardCard({ text: "Text" });
      setup({
        dashboard: { ...testDashboard, dashcards: [textCard] },
        dashcard: textCard,
        dashcardData: {},
        isEditing: true,
      });

      expect(
        screen.queryByLabelText("Visualize another way"),
      ).not.toBeInTheDocument();
      expect(screen.queryByLabelText("Edit card")).not.toBeInTheDocument();

      await user.click(screen.getByLabelText("Show visualization options"));

      const sidebar = await screen.findByTestId("chartsettings-sidebar");
      expect(
        within(sidebar).getByText("Vertical Alignment"),
      ).toBeInTheDocument();
      expect(
        within(sidebar).getByText("Horizontal Alignment"),
      ).toBeInTheDocument();
      expect(within(sidebar).getByText("Show background")).toBeInTheDocument();
    });

    it("should show filter and duplicate actions, but no visualization options or edit actions, for heading cards", () => {
      const headingCard = createMockHeadingDashboardCard({ text: "Heading" });
      setup({
        dashboard: { ...testDashboard, dashcards: [headingCard] },
        dashcard: headingCard,
        dashcardData: {},
        isEditing: true,
      });

      expect(screen.getByLabelText("Add a filter")).toBeInTheDocument();
      expect(screen.getByLabelText("Duplicate")).toBeInTheDocument();
      expect(
        screen.queryByLabelText("Show visualization options"),
      ).not.toBeInTheDocument();
      expect(screen.queryByLabelText("Edit card")).not.toBeInTheDocument();
    });

    it("should show a 'replace card' action for erroring queries", async () => {
      setup({ isEditing: true, dashcardData: erroringDashcardData });
      expect(screen.getByLabelText("Replace")).toBeInTheDocument();
    });

    it("should show correct editing actions for viz types supported by visualizer", () => {
      const dashcard = createMockDashboardCard({
        card: createMockCard({
          name: "My Card",
          description: "This is a table card",
          display: "bar",
        }),
      });

      setup({
        dashboard: {
          ...testDashboard,
          dashcards: [dashcard],
        },
        dashcard,
        isEditing: true,
      });

      expect(
        screen.getByLabelText("Visualize another way"),
      ).toBeInTheDocument();
      expect(
        screen.queryByLabelText("Show visualization options"),
      ).not.toBeInTheDocument();
    });

    it("should show correct editing actions for viz types not supported by visualizer", () => {
      const dashcard = createMockDashboardCard({
        card: createMockCard({
          name: "My Card",
          description: "This is a table card",
          display: "smartscalar",
        }),
      });

      setup({
        dashboard: {
          ...testDashboard,
          dashcards: [dashcard],
        },
        dashcard,
        isEditing: true,
      });

      expect(
        screen.getByLabelText("Visualize another way"),
      ).toBeInTheDocument();
      expect(
        screen.getByLabelText("Show visualization options"),
      ).toBeInTheDocument();
      expect(
        screen.queryByLabelText("Edit visualization"),
      ).not.toBeInTheDocument();
    });

    it("should not show 'Visualize another way' for sankey cards (metabase#65317)", () => {
      const dashcard = createMockDashboardCard({
        card: createMockCard({
          name: "My Card",
          display: "sankey",
        }),
      });

      setup({
        dashboard: {
          ...testDashboard,
          dashcards: [dashcard],
        },
        dashcard,
        isEditing: true,
      });

      // Anchor: prove sankey is routed as a non-visualizer type.
      expect(
        screen.getByLabelText("Show visualization options"),
      ).toBeInTheDocument();
      expect(
        screen.queryByLabelText("Visualize another way"),
      ).not.toBeInTheDocument();
    });

    it.each([
      ["heading", createMockHeadingDashboardCard()],
      ["text", createMockTextDashboardCard()],
      ["link", createMockLinkDashboardCard()],
    ])("should not show a 'replace card' action for %s cards", (_, card) => {
      setup({
        dashboard: {
          ...testDashboard,
          dashcards: [card],
        },
        dashcard: card,
        dashcardData: {},
        isEditing: true,
      });
      expect(screen.queryByLabelText("Replace")).not.toBeInTheDocument();
    });

    describe("'add filter' action", () => {
      it("should be visible for heading cards", () => {
        const headingCard = createMockHeadingDashboardCard();
        setup({
          dashboard: {
            ...testDashboard,
            dashcards: [headingCard],
          },
          dashcard: headingCard,
          dashcardData: {},
          isEditing: true,
        });
        expect(screen.getByLabelText("Add a filter")).toBeInTheDocument();
      });

      it("should be visible for question cards", () => {
        const dashcard = createMockDashboardCard({
          card: createMockCard({
            dataset_query: ORDERS_QUERY,
          }),
        });
        setup({
          dashboard: {
            ...testDashboard,
            dashcards: [dashcard],
          },
          dashcard,
          dashcardData: {},
          isEditing: true,
          withMetadata: true,
        });
        expect(screen.getByLabelText("Add a filter")).toBeInTheDocument();
      });

      it("should not be visible for question cards when user cannot edit the question", () => {
        const dashcard = createMockDashboardCard({
          card: createMockCard({
            can_write: false,
            dataset_query: ORDERS_QUERY,
          }),
        });
        setup({
          dashboard: {
            ...testDashboard,
            dashcards: [dashcard],
          },
          dashcard,
          dashcardData: {},
          isEditing: true,
          withMetadata: true,
        });
        expect(screen.queryByLabelText("Add a filter")).not.toBeInTheDocument();
      });

      it("should not be visible for question cards when user has no data permissions (metabase#8472)", () => {
        const dashcard = createMockDashboardCard({
          card: createMockCard({
            can_write: true,
            dataset_query: ORDERS_QUERY,
          }),
        });
        // No `withMetadata`: a user without data permissions gets no metadata
        // for the card's database, so the query is not editable.
        setup({
          dashboard: {
            ...testDashboard,
            dashcards: [dashcard],
          },
          dashcard,
          dashcardData: {},
          isEditing: true,
        });
        expect(
          screen.getByTestId("dashboardcard-actions-panel"),
        ).toBeInTheDocument();
        expect(screen.queryByLabelText("Add a filter")).not.toBeInTheDocument();
      });

      it.each([
        ["action", createMockActionDashboardCard()],
        ["text", createMockTextDashboardCard()],
        ["link", createMockLinkDashboardCard()],
        ["iframe", createMockIFrameDashboardCard()],
        ["placeholder", createMockPlaceholderDashboardCard()],
      ])("should not be visible for %s cards", (_, dashcard) => {
        setup({
          dashboard: {
            ...testDashboard,
            dashcards: [dashcard],
          },
          dashcard,
          dashcardData: {},
          isEditing: true,
        });
        expect(screen.queryByLabelText("Add a filter")).not.toBeInTheDocument();
      });
    });
  });

  describe("parameter mapping without data permissions (metabase#8472)", () => {
    const parameter = createMockParameter({
      id: "text-param",
      name: "Text",
      slug: "text",
      type: "string/=",
      sectionId: "string",
    });
    const dashboard = createMockDashboard({ parameters: [parameter] });

    function setupMapper({ withMetadata }: { withMetadata: boolean }) {
      const dashcard = createMockDashboardCard({
        dashboard_id: dashboard.id,
        size_x: 6,
        size_y: 4,
        card: createMockCard({
          can_write: true,
          dataset_query: ORDERS_QUERY,
        }),
      });
      setup({
        dashboard: { ...dashboard, dashcards: [dashcard] },
        dashcard,
        dashcardData: {},
        isEditing: true,
        isEditingParameter: true,
        editingParameterId: parameter.id,
        withMetadata,
      });
    }

    it("should show a key icon instead of the column picker when the user has no data permissions", async () => {
      setupMapper({ withMetadata: false });

      const mapper = screen.getByTestId("parameter-mapper-container");
      expect(
        within(mapper).getByText(/Column to filter on/),
      ).toBeInTheDocument();
      expect(within(mapper).queryByText("Select…")).not.toBeInTheDocument();

      const button = within(mapper).getByRole("button", {
        name: "You don’t have permission to see this question’s columns.",
      });
      expect(
        within(button).getByRole("img", { name: /key/ }),
      ).toBeInTheDocument();
    });

    it("should show the column picker and no key icon when the user has data permissions", () => {
      setupMapper({ withMetadata: true });

      const mapper = screen.getByTestId("parameter-mapper-container");
      expect(within(mapper).getByText("Select…")).toBeInTheDocument();
      expect(queryIcon("key")).not.toBeInTheDocument();
    });
  });

  describe("inline parameters", () => {
    it("should show inline parameters even when the card has an error and user cannot edit (GHY-3228)", () => {
      const parameter = createMockParameter({
        id: "param-1",
        name: "State",
        type: "string/=",
        slug: "state",
      });

      const nativeCard = createMockCard({
        name: "SQL Card",
        query_type: "native",
        dataset_query: NATIVE_QUERY,
        can_write: false,
      });

      const dashcard = createMockDashboardCard({
        card: nativeCard,
        inline_parameters: [parameter.id],
        parameter_mappings: [
          {
            card_id: nativeCard.id,
            parameter_id: parameter.id,
            target: ["variable", ["template-tag", "state"]],
          },
        ],
      });

      const dashboard = createMockDashboard({
        parameters: [parameter],
        dashcards: [dashcard],
      });

      const dashcardData: DashCardDataMap = {
        [dashcard.id]: {
          [nativeCard.id]: createMockDataset({
            data: createMockDatasetData({ rows: [], cols: [] }),
            database_id: 1,
            context: "dashboard",
            status: "error",
            error: { status: 400 },
          }),
        },
      };

      jest
        .spyOn(dashboardSelectors, "getDashCardInlineValuePopulatedParameters")
        .mockReturnValue([{ ...parameter, value: null }]);

      setup({
        dashboard,
        dashcard,
        dashcardData,
      });

      // The inline parameter filter should be visible even when the card
      // errors and the user cannot edit the question. Before the fix,
      // both inline parameters and the download button were gated behind
      // DashCardMenu.shouldRender(), which returned false in this case.
      expect(screen.getByText("State")).toBeInTheDocument();
    });

    it("should hide inline parameters when the card returns a 403 error (no view-data permission) (GHY-3228)", () => {
      const parameter = createMockParameter({
        id: "param-1",
        name: "State",
        type: "string/=",
        slug: "state",
      });

      const nativeCard = createMockCard({
        name: "SQL Card",
        query_type: "native",
        dataset_query: NATIVE_QUERY,
        can_write: false,
      });

      const dashcard = createMockDashboardCard({
        card: nativeCard,
        inline_parameters: [parameter.id],
        parameter_mappings: [
          {
            card_id: nativeCard.id,
            parameter_id: parameter.id,
            target: ["variable", ["template-tag", "state"]],
          },
        ],
      });

      const dashboard = createMockDashboard({
        parameters: [parameter],
        dashcards: [dashcard],
      });

      const dashcardData: DashCardDataMap = {
        [dashcard.id]: {
          [nativeCard.id]: createMockDataset({
            data: createMockDatasetData({ rows: [], cols: [] }),
            database_id: 1,
            context: "dashboard",
            status: "error",
            error: { status: 403 },
          }),
        },
      };

      jest
        .spyOn(dashboardSelectors, "getDashCardInlineValuePopulatedParameters")
        .mockReturnValue([{ ...parameter, value: null }]);

      setup({
        dashboard,
        dashcard,
        dashcardData,
      });

      // When the user has no view-data permission (403), the inline
      // parameter filter should be hidden — there's no point showing
      // a filter for data the user can't access.
      expect(screen.queryByText("State")).not.toBeInTheDocument();
    });

    describe("Number cards", () => {
      // The Number chart loads on demand; load it up front so the render does not suspend mid-test.
      beforeAll(() => loadVisualizationComponents(["scalar"]));

      const parameter = createMockParameter({
        id: "param-1",
        name: "Category",
        type: "string/=",
        slug: "category",
      });
      const numberCard = createMockCard({
        name: "Sum of Total",
        display: "scalar",
      });
      // tall enough for the parameter mapper to show the card title header
      const dashcard = createMockDashboardCard({
        card: numberCard,
        inline_parameters: [parameter.id],
        size_y: 2,
      });
      const dashboard = createMockDashboard({
        parameters: [parameter],
        dashcards: [dashcard],
      });
      const dashcardData: DashCardDataMap = {
        [dashcard.id]: {
          [numberCard.id]: createMockDataset({
            data: createMockDatasetData({
              rows: [[100]],
              cols: [createMockNumericColumn({ name: "sum" })],
            }),
            database_id: 1,
            context: "dashboard",
            status: "completed",
          }),
        },
      };

      beforeEach(() => {
        jest
          .spyOn(
            dashboardSelectors,
            "getDashCardInlineValuePopulatedParameters",
          )
          .mockReturnValue([{ ...parameter, value: ["Gadget"] }]);
      });

      it("should show the card-level filters as a compact menu instead of the header list", () => {
        setup({ dashboard, dashcard, dashcardData });

        expect(
          screen.getByTestId("show-filter-parameter-button"),
        ).toBeInTheDocument();
        expect(
          screen.getByTestId("show-filter-parameter-count"),
        ).toHaveTextContent("1");
        expect(screen.queryByText("Category")).not.toBeInTheDocument();
      });

      it("should hide the card-level filters while a parameter is being edited, when the mapper shows the title", () => {
        setup({
          dashboard,
          dashcard,
          dashcardData,
          isEditing: true,
          isEditingParameter: true,
        });

        expect(
          screen.queryByTestId("show-filter-parameter-button"),
        ).not.toBeInTheDocument();
        expect(screen.getByText("Sum of Total")).toBeInTheDocument();
      });
    });
  });
});
