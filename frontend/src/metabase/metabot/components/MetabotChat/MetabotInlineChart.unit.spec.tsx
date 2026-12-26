import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardDataset,
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
} from "__support__/server-mocks";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import type { GeneratedCard } from "metabase/api/ai-streaming/schemas";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { deserializeCard, parseHash } from "metabase/common/utils/card";
import { parseChartClipboard } from "metabase/common/utils/chart-clipboard";
import { markChartSaved } from "metabase/metabot/state";
import { Route } from "metabase/router";
import { checkNotNull } from "metabase/utils/types";
import { formatValue } from "metabase/value-formatting";
import { registerVisualizations } from "metabase/visualizations/register";
import { getComputedSettingsForSeries } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { RawSeries } from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockColumn,
} from "metabase-types/api/mocks";

import { MetabotInlineChart } from "./MetabotInlineChart";

// Visualization pulls in the whole charting stack; stub it to a sentinel so we
// can unit test MetabotInlineChart's run / render-states logic. The stub keeps
// the series it was given, for the tests of how values are formatted.
const mockVisualization = jest.fn();
jest.mock("metabase/visualizations/components/Visualization", () => ({
  __esModule: true,
  default: (props: unknown) => {
    mockVisualization(props);
    return <div data-testid="visualization" />;
  },
}));

registerVisualizations();

const datasetQuery = Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);

const PERSONAL_COLLECTION = createMockCollection({
  id: 1,
  name: "My personal collection",
  can_write: true,
  personal_owner_id: 1,
});

const ROOT_TEST_COLLECTION = createMockCollection({
  ...ROOT_COLLECTION,
  id: "root",
  can_write: false,
});

const value: GeneratedCard = {
  type: "card",
  id: "card-1",
  title: "Orders by month",
  description: "Monthly count of orders.",
  query: { id: "q-1", query: datasetQuery },
  display: "bar",
};

function setupSaveModalEndpoints() {
  setupCollectionByIdEndpoint({ collections: [PERSONAL_COLLECTION] });
  setupCollectionsEndpoints({
    collections: [PERSONAL_COLLECTION],
    rootCollection: ROOT_TEST_COLLECTION,
  });
  setupRecentViewsAndSelectionsEndpoints([], ["selections"]);
  setupRecentViewsAndSelectionsEndpoints(
    [],
    ["selections", "views"],
    {},
    false,
  );
  setupDatabasesEndpoints([]);
}

function setup(
  args: Parameters<typeof setupCardDataset>[0] = {},
  valueOverrides: Partial<GeneratedCard> = {},
  {
    readonly = false,
    messageId,
    isRerun,
  }: { readonly?: boolean; messageId?: string; isRerun?: boolean } = {},
) {
  setupCardDataset(args);
  return renderWithProviders(
    <MetabotInlineChart
      value={{ ...value, ...valueOverrides }}
      readonly={readonly}
      conversationId="convo-1"
      messageId={messageId}
      isRerun={isRerun}
      size="md"
    />,
  );
}

function getDatasetRequestHeaders() {
  const call = fetchMock.callHistory.lastCall("path:/api/dataset");
  return new Headers(call?.options.headers);
}

async function openSaveModal() {
  await userEvent.click(screen.getByRole("button", { name: "Save" }));
  return screen.findByTestId("save-question-modal");
}

async function submitSaveModal(modal: HTMLElement) {
  const saveButton = within(modal).getByRole("button", { name: "Save" });
  await waitFor(() => expect(saveButton).toBeEnabled());
  await userEvent.click(saveButton);
}

const PERCENT_SETTINGS = {
  column_settings: {
    '["name","conversion_rate"]': { number_style: "percent", decimals: 1 },
  },
} as const;

const RATE_COLUMNS = [
  createMockColumn({
    name: "orders",
    display_name: "Orders",
    base_type: "type/Integer",
    effective_type: "type/Integer",
  }),
  createMockColumn({
    name: "conversion_rate",
    display_name: "Conversion rate",
    base_type: "type/Float",
    effective_type: "type/Float",
  }),
];

/** The series the inline chart last gave the visualization. */
function lastSeriesDrawn(): RawSeries {
  const [props] = mockVisualization.mock.lastCall ?? [];
  return checkNotNull(props).rawSeries;
}

/** Each value of the row, formatted as the chart's settings format it. */
function formatRow(series: RawSeries, row: unknown[]) {
  const settings = getComputedSettingsForSeries(series);
  const { cols } = series[0].data;
  return row.map((value, index) =>
    String(formatValue(value, { ...settings.column?.(cols[index]) })),
  );
}

describe("MetabotInlineChart", () => {
  beforeEach(() => {
    fetchMock.clearHistory();
    mockVisualization.mockClear();
  });

  describe("column formats", () => {
    it("draws a rate as a percent beside a count it leaves alone", async () => {
      setup(
        { dataset: { data: { cols: RATE_COLUMNS, rows: [[1234, 0.423]] } } },
        { display: "table", visualization_settings: PERCENT_SETTINGS },
      );
      expect(await screen.findByTestId("visualization")).toBeInTheDocument();

      const series = lastSeriesDrawn();
      expect(series[0].card.visualization_settings).toEqual(PERCENT_SETTINGS);
      expect(formatRow(series, [1234, 0.423])).toEqual(["1,234", "42.3%"]);
    });

    it("draws a negative growth rate as a negative percent on a line chart", async () => {
      const columns = [
        createMockColumn({
          name: "month",
          display_name: "Month",
          base_type: "type/Date",
          effective_type: "type/Date",
          unit: "month",
        }),
        createMockColumn({
          name: "growth",
          display_name: "Growth",
          base_type: "type/Float",
          effective_type: "type/Float",
        }),
      ];
      setup(
        {
          dataset: {
            data: {
              cols: columns,
              rows: [
                ["2026-01-01", 0.1],
                ["2026-02-01", -0.15],
              ],
            },
          },
        },
        {
          display: "line",
          visualization_settings: {
            column_settings: {
              '["name","growth"]': { number_style: "percent" },
            },
          },
        },
      );
      expect(await screen.findByTestId("visualization")).toBeInTheDocument();

      const series = lastSeriesDrawn();
      expect(series[0].card.display).toBe("line");
      expect(formatRow(series, ["2026-02-01", -0.15])[1]).toBe("-15%");
    });

    it("draws the chart of an older message, which has no settings, with the defaults", async () => {
      setup({
        dataset: { data: { cols: RATE_COLUMNS, rows: [[1234, 0.423]] } },
      });
      expect(await screen.findByTestId("visualization")).toBeInTheDocument();

      const series = lastSeriesDrawn();
      expect(series[0].card.visualization_settings).toEqual({});
      expect(formatRow(series, [1234, 0.423])).toEqual(["1,234", "0.42"]);
    });

    it("keeps the settings in the copied chart and in the link to the question", async () => {
      const writeText = jest.fn().mockResolvedValue(undefined);
      Object.defineProperty(navigator, "clipboard", {
        value: { writeText },
        configurable: true,
      });
      setup({}, { visualization_settings: PERCENT_SETTINGS });

      await userEvent.click(screen.getByRole("button", { name: "Copy chart" }));
      const copied = parseChartClipboard(String(writeText.mock.lastCall?.[0]));
      expect(copied?.visualization_settings).toEqual(PERCENT_SETTINGS);

      const { hash } = new URL(
        checkNotNull(screen.getByText("Orders by month").getAttribute("href")),
        "http://localhost",
      );
      const card = deserializeCard(
        checkNotNull(parseHash(hash).serializedCard),
      );
      expect(card.visualization_settings).toEqual(PERCENT_SETTINGS);
    });
  });

  it("runs the embedded query and renders the visualization", async () => {
    setup();
    expect(screen.getByTestId("metabot-inline-chart")).toBeInTheDocument();
    expect(await screen.findByTestId("visualization")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("path:/api/dataset")).toBe(true);
  });

  it("names the conversation and the message in the request headers, not in the query", async () => {
    setup({}, {}, { messageId: "msg-1" });
    expect(await screen.findByTestId("visualization")).toBeInTheDocument();

    const headers = getDatasetRequestHeaders();
    expect(headers.get("X-Metabase-Metabot-Conversation-Id")).toBe("convo-1");
    expect(headers.get("X-Metabase-Metabot-Message-Id")).toBe("msg-1");
    expect(headers.get("X-Metabase-Metabot-Rerun")).toBe("false");

    const call = fetchMock.callHistory.lastCall("path:/api/dataset");
    expect(String(call?.options.body)).not.toContain("metabot_run");
  });

  it("marks the run of a chart that is drawn again as a rerun", async () => {
    setup({}, {}, { messageId: "msg-rerun", isRerun: true });
    expect(await screen.findByTestId("visualization")).toBeInTheDocument();

    expect(getDatasetRequestHeaders().get("X-Metabase-Metabot-Rerun")).toBe(
      "true",
    );
  });

  it("marks the run of a chart that mounts again as a rerun", async () => {
    const { unmount } = setup({}, {}, { messageId: "msg-remount" });
    expect(await screen.findByTestId("visualization")).toBeInTheDocument();
    expect(getDatasetRequestHeaders().get("X-Metabase-Metabot-Rerun")).toBe(
      "false",
    );
    unmount();
    fetchMock.clearHistory();

    renderWithProviders(
      <MetabotInlineChart
        value={value}
        conversationId="convo-1"
        messageId="msg-remount"
        size="md"
      />,
    );
    expect(await screen.findByTestId("visualization")).toBeInTheDocument();
    expect(getDatasetRequestHeaders().get("X-Metabase-Metabot-Rerun")).toBe(
      "true",
    );
  });

  it("waits for Run query to be clicked before running in readonly mode", async () => {
    setup({}, {}, { readonly: true });
    expect(fetchMock.callHistory.called("path:/api/dataset")).toBe(false);
    expect(screen.queryByTestId("visualization")).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Run query" }));

    expect(await screen.findByTestId("visualization")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("path:/api/dataset")).toBe(true);
  });

  it("shows the title as a link", () => {
    setup();
    expect(screen.getByText("Orders by month")).toHaveAttribute(
      "target",
      "_blank",
    );
  });

  it("does not render the visualization while results are loading", () => {
    setup();
    expect(screen.queryByTestId("visualization")).not.toBeInTheDocument();
  });

  it("shows an error message when the request fails", async () => {
    setup({ status: 500 });
    expect(screen.queryByTestId("visualization")).not.toBeInTheDocument();
    expect(
      await screen.findByText("There was a problem displaying this chart."),
    ).toBeInTheDocument();
  });

  it("shows an error message when the dataset comes back with an error", async () => {
    setup({ dataset: { error: "Something went wrong" } });
    expect(screen.queryByTestId("visualization")).not.toBeInTheDocument();
    expect(
      await screen.findByText("There was a problem displaying this chart."),
    ).toBeInTheDocument();
  });

  it("surfaces a permission error with the permission message", async () => {
    setup({
      dataset: {
        error: "no access",
        error_type: "missing-required-permissions",
      },
    });
    expect(
      await screen.findByText(
        "Sorry, you don't have permission to see this card.",
      ),
    ).toBeInTheDocument();
  });

  it("shows the curated error text when present", async () => {
    setup({
      dataset: {
        error: "Column FOO does not exist",
        error_is_curated: true,
      },
    });
    expect(
      await screen.findByText("Column FOO does not exist"),
    ).toBeInTheDocument();
  });

  describe("saving", () => {
    it("opens the save modal when Save is clicked", async () => {
      setupSaveModalEndpoints();
      setup();

      expect(
        screen.queryByTestId("save-question-modal"),
      ).not.toBeInTheDocument();

      const modal = await openSaveModal();
      expect(within(modal).getByLabelText("Name")).toHaveValue(
        "Orders by month",
      );
      expect(within(modal).getByLabelText("Description")).toHaveValue(
        "Monthly count of orders.",
      );
    });

    it("does not render the Save button in readonly mode", () => {
      setup({}, {}, { readonly: true });
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });

    it("saves the chart's card through the metabot endpoint", async () => {
      setupSaveModalEndpoints();
      fetchMock.post(
        "express:/api/metabot/conversations/:id/saved-entity",
        createMockCard({ id: 99, metabot_chart_id: "card-1" }),
        {
          name: "save-entity",
          matchPartialBody: true,
          body: {
            chart_id: "card-1",
            card: {
              display: "bar",
              name: "Orders by month",
              description: "Monthly count of orders.",
              dataset_query: datasetQuery,
              visualization_settings: PERCENT_SETTINGS,
            },
          },
        },
      );
      setupCardEndpoints(
        createMockCard({ id: 99, metabot_chart_id: "card-1" }),
      );
      setup({}, { visualization_settings: PERCENT_SETTINGS });

      const modal = await openSaveModal();
      await submitSaveModal(modal);

      await waitFor(() => {
        expect(fetchMock.callHistory.called("save-entity")).toBe(true);
      });
    });

    it("replaces the Save button with a Saved link after saving", async () => {
      setupSaveModalEndpoints();
      fetchMock.post(
        "express:/api/metabot/conversations/:id/saved-entity",
        createMockCard({ id: 99, metabot_chart_id: "card-1" }),
      );
      setupCardEndpoints(
        createMockCard({ id: 99, metabot_chart_id: "card-1" }),
      );
      setup();

      const modal = await openSaveModal();
      await submitSaveModal(modal);

      await waitFor(() => {
        expect(
          screen.queryByRole("button", { name: "Save" }),
        ).not.toBeInTheDocument();
      });
      expect(await screen.findByText("Saved")).toBeInTheDocument();
    });

    it("points the title at the saved question instead of the ad-hoc URL after saving", async () => {
      setupCardDataset();
      setupCardEndpoints(
        createMockCard({ id: 99, metabot_chart_id: "card-1" }),
      );
      const { store } = renderWithProviders(
        <Route
          path="/"
          element={
            <MetabotInlineChart
              value={value}
              readonly={false}
              conversationId="convo-1"
              size="md"
            />
          }
        />,
        { withRouter: true },
      );

      expect(await screen.findByText("Orders by month")).toHaveAttribute(
        "href",
        expect.stringContaining("/question#"),
      );

      act(() => {
        store.dispatch(markChartSaved({ entityId: "card-1", cardId: 99 }));
      });

      await waitFor(() => {
        expect(screen.getByText("Orders by month")).toHaveAttribute(
          "href",
          expect.stringContaining("/question/99"),
        );
      });
    });

    it("flips back to unsaved when the saved card's origin link is severed", async () => {
      setupCardEndpoints(createMockCard({ id: 99, metabot_chart_id: null }));
      const { store } = setup();

      act(() => {
        store.dispatch(markChartSaved({ entityId: "card-1", cardId: 99 }));
      });

      expect(
        await screen.findByRole("button", { name: "Save" }),
      ).toBeInTheDocument();
      expect(screen.queryByText("Saved")).not.toBeInTheDocument();
    });

    it("flips back to unsaved when the saved card is gone (404)", async () => {
      fetchMock.get("path:/api/card/99", { status: 404 });
      const { store } = setup();

      act(() => {
        store.dispatch(markChartSaved({ entityId: "card-1", cardId: 99 }));
      });

      expect(
        await screen.findByRole("button", { name: "Save" }),
      ).toBeInTheDocument();
      expect(screen.queryByText("Saved")).not.toBeInTheDocument();
    });

    it("stays saved when the card fetch fails transiently", async () => {
      fetchMock.get(
        "path:/api/card/99",
        { status: 500 },
        { name: "card-error" },
      );
      const { store } = setup();

      act(() => {
        store.dispatch(markChartSaved({ entityId: "card-1", cardId: 99 }));
      });

      await waitFor(() => {
        expect(fetchMock.callHistory.called("card-error")).toBe(true);
      });

      expect(await screen.findByText("Saved")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });

    it("shows a short 'Saved' link once the chart is marked saved", async () => {
      setupCardEndpoints(
        createMockCard({ id: 99, metabot_chart_id: "card-1" }),
      );
      const { store } = setup();

      act(() => {
        store.dispatch(markChartSaved({ entityId: "card-1", cardId: 99 }));
      });

      expect(await screen.findByText("Saved")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("copying", () => {
    it("copies the chart payload to the clipboard", async () => {
      const writeText = jest.fn().mockResolvedValue(undefined);
      Object.defineProperty(navigator, "clipboard", {
        value: { writeText },
        configurable: true,
      });
      setup();

      await userEvent.click(screen.getByRole("button", { name: "Copy chart" }));

      expect(writeText).toHaveBeenCalledTimes(1);
      const payload = parseChartClipboard(writeText.mock.calls[0][0]);
      expect(payload?.display).toBe("bar");
      expect(payload?.name).toBe("Orders by month");
      expect(payload?.description).toBe("Monthly count of orders.");
      expect(payload?.dataset_query).toEqual(datasetQuery);
    });
  });
});
