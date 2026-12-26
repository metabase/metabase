import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCardQueryMetadataEndpoint,
} from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import type { MetabaseProviderProps } from "embedding-sdk-bundle/types/metabase-provider";
import type { VisualizerColumnReference } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockDataset,
  createMockDatasetData,
  createMockDatetimeColumn,
  createMockNumericColumn,
  createMockVisualizerDashboardCard,
} from "metabase-types/api/mocks";

import type { SdkDashboardProps } from "../SdkDashboard";
import { SdkDashboard } from "../SdkDashboard";

import { TEST_DASHBOARD_ID, setupSdkDashboard } from "./setup";

const SERIES_A_CARD = createMockCard({
  id: 101,
  name: "Series A question",
  display: "line",
});
const SERIES_B_CARD = createMockCard({
  id: 102,
  name: "Series B question",
  display: "line",
});

const getColumnRef = (
  name: string,
  originalName: string,
  cardId: number,
): VisualizerColumnReference => ({
  name,
  originalName,
  sourceId: `card:${cardId}`,
});

const VISUALIZER_DASHCARD = createMockVisualizerDashboardCard({
  id: 77,
  dashboard_id: TEST_DASHBOARD_ID,
  dashboard_tab_id: 1,
  card_id: SERIES_A_CARD.id,
  card: SERIES_A_CARD,
  series: [SERIES_B_CARD],
  size_x: 12,
  size_y: 8,
  visualization_settings: {
    visualization: {
      display: "line",
      columnValuesMapping: {
        COLUMN_1: [getColumnRef("COLUMN_1", "CREATED_AT", SERIES_A_CARD.id)],
        COLUMN_2: [getColumnRef("COLUMN_2", "count", SERIES_A_CARD.id)],
        COLUMN_3: [getColumnRef("COLUMN_3", "CREATED_AT", SERIES_B_CARD.id)],
        COLUMN_4: [getColumnRef("COLUMN_4", "count", SERIES_B_CARD.id)],
      },
      settings: {
        "card.title": "Visualizer chart",
        "graph.dimensions": ["COLUMN_1", "COLUMN_3"],
        "graph.metrics": ["COLUMN_2", "COLUMN_4"],
      },
    },
  },
});

const VISUALIZER_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [
      createMockDatetimeColumn({
        name: "CREATED_AT",
        display_name: "Created At",
        source: "breakout",
      }),
      createMockNumericColumn({
        name: "count",
        display_name: "Count",
        source: "aggregation",
      }),
    ],
    rows: [
      ["2024-01-01T00:00:00Z", 1],
      ["2024-02-01T00:00:00Z", 2],
    ],
  }),
});

const setup = async (
  options: {
    props?: Partial<SdkDashboardProps>;
    providerProps?: Partial<MetabaseProviderProps>;
    isLocaleLoading?: boolean;
    dashboardName?: string;
  } = {},
) => {
  return setupSdkDashboard({
    ...options,
    component: SdkDashboard,
  });
};

describe("SdkDashboard", () => {
  it("should render a loader when a locale is loading", async () => {
    await setup({ isLocaleLoading: true });

    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
  });

  it("should render dashboard cards", async () => {
    await setup();

    expect(screen.getByText("Here is a card title")).toBeInTheDocument();
    expect(screen.getByText("Some card text")).toBeInTheDocument();
  });

  it("should allow to navigate to a question from dashboard", async () => {
    await setup();

    await userEvent.click(screen.getByText("Here is a card title"));

    expect(
      await screen.findByTestId("query-visualization-root"),
    ).toBeInTheDocument();
  });

  it("should allow to navigate back to dashboard from a question", async () => {
    await setup({ dashboardName: "Test dashboard" });

    await userEvent.click(screen.getByText("Here is a card title"));

    expect(
      await screen.findByTestId("query-visualization-root"),
    ).toBeInTheDocument();

    expect(screen.getByLabelText("Back to Test dashboard")).toBeInTheDocument();

    await userEvent.click(screen.getByLabelText("Back to Test dashboard"));

    expect(await screen.findByTestId("dashboard-grid")).toBeInTheDocument();

    // do not reload dashboard data on navigate back
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${TEST_DASHBOARD_ID}`),
    ).toHaveLength(1);
  });

  it("should allow to navigate back to dashboard from a question with empty results", async () => {
    await setup({ dashboardName: "Test dashboard" });

    await userEvent.click(screen.getByText("Here is a card title"));

    expect(
      await screen.findByTestId("query-visualization-root"),
    ).toBeInTheDocument();

    expect(screen.getByLabelText("Back to Test dashboard")).toBeInTheDocument();

    await userEvent.click(screen.getByText("Back to previous results"));

    expect(await screen.findByTestId("dashboard-grid")).toBeInTheDocument();

    // do not reload dashboard data on navigate back
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${TEST_DASHBOARD_ID}`),
    ).toHaveLength(1);
  });

  it("should support onLoad, onLoadWithoutCards handlers", async () => {
    const onLoad = jest.fn();
    const onLoadWithoutCards = jest.fn();
    const { dashboard } = await setup({
      props: { onLoad, onLoadWithoutCards },
    });

    expect(onLoadWithoutCards).toHaveBeenCalledTimes(1);
    expect(onLoadWithoutCards).toHaveBeenLastCalledWith(dashboard);

    await waitFor(() => {
      return fetchMock.callHistory.called(
        `path:/api/card/${dashboard.dashcards[0].card_id}/query`,
      );
    });
    expect(onLoad).toHaveBeenCalledTimes(1);
    expect(onLoad).toHaveBeenLastCalledWith(dashboard);
  });

  it("should support global dashboard load event handlers", async () => {
    const onLoad = jest.fn();
    const onLoadWithoutCards = jest.fn();

    const { dashboard } = await setup({
      providerProps: {
        eventHandlers: {
          onDashboardLoad: onLoad,
          onDashboardLoadWithoutCards: onLoadWithoutCards,
        },
      },
    });

    expect(onLoadWithoutCards).toHaveBeenCalledTimes(1);
    expect(onLoadWithoutCards).toHaveBeenLastCalledWith(dashboard);

    await waitFor(() => {
      return fetchMock.callHistory.called(
        `path:/api/card/${dashboard.dashcards[0].card_id}/query`,
      );
    });

    expect(onLoad).toHaveBeenCalledTimes(1);
    expect(onLoad).toHaveBeenLastCalledWith(dashboard);
  });

  it("should render a custom dashcard menu if one is provided with a user plugin", async () => {
    const onClickCustomAction = jest.fn();
    await setup({
      props: {
        withDownloads: true,
        plugins: {
          dashboard: {
            dashboardCardMenu: {
              withDownloads: true,
              withEditLink: true,
              customItems: [
                {
                  iconName: "chevronright",
                  label: "Custom Action",
                  onClick: onClickCustomAction,
                },
              ],
            },
          },
        },
      },
    });

    expect(await screen.findByTestId("dashboard-grid")).toBeInTheDocument();

    const dashcard = screen.getAllByTestId("dashcard").at(0);
    expect(dashcard).toBeInTheDocument();

    await userEvent.click(within(dashcard!).getByTestId("dashcard-menu"));

    const dashcardMenuPopover = await screen.findByRole("menu");
    expect(
      within(dashcardMenuPopover).getByText("Download results"),
    ).toBeInTheDocument();
    expect(
      within(dashcardMenuPopover).getByText("Edit question"),
    ).toBeInTheDocument();
    expect(
      within(dashcardMenuPopover).getByText("Custom Action"),
    ).toBeInTheDocument();

    await userEvent.click(
      within(dashcardMenuPopover).getByText("Custom Action"),
    );

    expect(dashcardMenuPopover).not.toBeInTheDocument();
    expect(onClickCustomAction).toHaveBeenCalled();
  });

  it("should render a custom dashcard menu if one is provided globally via MetabaseProvider (metabase#EMB-2049)", async () => {
    const onClickCustomAction = jest.fn();
    await setup({
      props: {
        withDownloads: true,
      },
      providerProps: {
        pluginsConfig: {
          dashboard: {
            dashboardCardMenu: {
              withDownloads: true,
              withEditLink: true,
              customItems: [
                {
                  iconName: "chevronright",
                  label: "Custom Action",
                  onClick: onClickCustomAction,
                },
              ],
            },
          },
        },
      },
    });

    expect(await screen.findByTestId("dashboard-grid")).toBeInTheDocument();

    const dashcard = screen.getAllByTestId("dashcard").at(0);
    expect(dashcard).toBeInTheDocument();

    await userEvent.click(within(dashcard!).getByTestId("dashcard-menu"));

    const dashcardMenuPopover = await screen.findByRole("menu");
    expect(
      within(dashcardMenuPopover).getByText("Download results"),
    ).toBeInTheDocument();
    expect(
      within(dashcardMenuPopover).getByText("Edit question"),
    ).toBeInTheDocument();
    expect(
      within(dashcardMenuPopover).getByText("Custom Action"),
    ).toBeInTheDocument();

    await userEvent.click(
      within(dashcardMenuPopover).getByText("Custom Action"),
    );

    expect(dashcardMenuPopover).not.toBeInTheDocument();
    expect(onClickCustomAction).toHaveBeenCalled();
  });

  it("should open questions from visualizer dashcard title menu", async () => {
    fetchMock.post(
      "express:/api/dashboard/:dashboardId/dashcard/:dashcardId/card/:cardId/query",
      VISUALIZER_DATASET,
    );
    [SERIES_A_CARD, SERIES_B_CARD].forEach((card) => {
      setupCardEndpoints(card);
      setupCardQueryEndpoints(card, VISUALIZER_DATASET);
      setupCardQueryMetadataEndpoint(card, createMockCardQueryMetadata());
    });
    await setupSdkDashboard({
      component: SdkDashboard,
      dashcards: [VISUALIZER_DASHCARD],
    });

    await userEvent.click(await screen.findByText("Visualizer chart"));

    const menu = await screen.findByTestId("legend-caption-menu");
    await userEvent.click(
      within(menu).getByRole("menuitem", { name: "Series B question" }),
    );

    expect(
      await screen.findByTestId("query-visualization-root"),
    ).toBeInTheDocument();
  });
});
