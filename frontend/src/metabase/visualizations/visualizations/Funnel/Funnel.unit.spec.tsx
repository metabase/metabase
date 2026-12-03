import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import { ThemeProvider } from "metabase/ui";
import { registerVisualizations } from "metabase/visualizations/register";
import type { VisualizationProps } from "metabase/visualizations/types";
import { loadVisualizationComponents } from "metabase/viz-core";
import type { RowValues, VisualizationSettings } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockNumericColumn,
  createMockSingleSeries,
  createMockVisualizationSettings,
} from "metabase-types/api/mocks";

import { Funnel } from "./Funnel";

registerVisualizations();

// Chart components are loaded on demand. Register them up front so each test
// renders in one pass and can be run on its own.
beforeAll(() => loadVisualizationComponents(["funnel"]));

const cardTitle = "cardTitle";

type SetupFunnelProps = { rows?: RowValues[] } & Pick<
  VisualizationProps,
  "showTitle"
> &
  Partial<
    Pick<
      VisualizationProps,
      "visualizationIsClickable" | "onVisualizationClick"
    >
  >;

const setup = (
  funnelProps: SetupFunnelProps,
  visualizationSettings: VisualizationSettings = {},
) => {
  const card = createMockCard({
    display: "funnel",
  });

  const series = createMockSingleSeries(
    card,
    createMockDataset({
      data: createMockDatasetData({
        cols: [
          createMockColumn({ id: 1, name: "foo", display_name: "foo" }),
          createMockNumericColumn({
            id: 2,
            name: "bar",
            display_name: "bar",
          }),
        ],
        rows: funnelProps.rows ?? [
          [10, 20],
          [100, 200],
        ],
      }),
    }),
  );

  const settings = createMockVisualizationSettings({
    "card.title": cardTitle,
    "funnel.metric": "bar",
    "funnel.dimension": "foo",
    column: jest.fn(),
    ...visualizationSettings,
  });
  const funnelPropsForRender: VisualizationProps = {
    series: [series],
    rawSeries: [series],
    data: series.data,
    card,
    settings,
    fontFamily: "Lato",
    isFullscreen: false,
    isQueryBuilder: false,
    isEmbeddingSdk: false,
    showTitle: funnelProps.showTitle,
    isDashboard: false,
    isDocument: false,
    isVisualizer: false,
    isVisualizerCard: false,
    isEditing: false,
    isMetricsViewer: false,
    isMobile: false,
    isSettings: false,
    width: 500,
    height: 300,
    visualizationIsClickable:
      funnelProps.visualizationIsClickable ?? (() => false),
    onRender: () => undefined,
    onRenderError: () => undefined,
    onActionDismissal: () => undefined,
    onHoverChange: () => undefined,
    onVisualizationClick: funnelProps.onVisualizationClick ?? (() => undefined),
    onUpdateVisualizationSettings: () => undefined,
    dispatch: jest.fn(),
  };

  const renderFunnel = (overrides: VisualizationSettings = {}) => (
    <ThemeProvider>
      <Funnel
        {...funnelPropsForRender}
        settings={{ ...settings, ...overrides }}
      />
    </ThemeProvider>
  );
  const { rerender } = renderWithProviders(renderFunnel());
  return {
    rerenderSettings: (overrides: VisualizationSettings) =>
      rerender(renderFunnel(overrides)),
  };
};

describe("Funnel", () => {
  it("should not render the title when showTitle=false", async () => {
    setup({ showTitle: false });
    expect(screen.queryByText(cardTitle)).not.toBeInTheDocument();
  });

  it("should render the title when showTitle=true", async () => {
    setup({ showTitle: true });
    expect(screen.getByText(cardTitle)).toBeInTheDocument();
  });

  it("drills into the focused funnel step from the keyboard", async () => {
    const onVisualizationClick = jest.fn<
      void,
      Parameters<NonNullable<VisualizationProps["onVisualizationClick"]>>
    >();
    setup(
      {
        showTitle: false,
        visualizationIsClickable: () => true,
        onVisualizationClick,
      },
      { "funnel.type": "funnel" },
    );

    await userEvent.tab();
    const first = screen.getByRole("button", { name: "100" });
    expect(first).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(onVisualizationClick).toHaveBeenCalledTimes(1);
    expect(onVisualizationClick).toHaveBeenCalledWith(
      expect.objectContaining({ value: 200, element: first }),
    );
  });

  it("keeps the same funnel step focused when the steps reorder", async () => {
    const { rerenderSettings } = setup({
      showTitle: false,
      visualizationIsClickable: () => true,
      rows: [
        ["10", 20],
        ["100", 200],
        ["1000", 2000],
      ],
    });

    await userEvent.tab();
    const step = screen.getByRole("button", { name: "100" });
    expect(step).toHaveFocus();
    rerenderSettings({
      "funnel.rows": ["10", "1000", "100"].map((key) => ({
        key,
        name: key,
        enabled: true,
      })),
    });
    expect(screen.getByRole("button", { name: "100" })).toHaveFocus();
  });

  describe("funnel bar chart", () => {
    const setupFunnelBarChart = (funnelProps: SetupFunnelProps) =>
      setup(funnelProps, { "funnel.type": "bar" });

    it("should not render the title when showTitle=false", async () => {
      setupFunnelBarChart({ showTitle: false });
      expect(screen.queryByText(cardTitle)).not.toBeInTheDocument();
    });

    it("should render the title when showTitle=true", async () => {
      setupFunnelBarChart({ showTitle: true });
      expect(screen.getByText(cardTitle)).toBeInTheDocument();
    });
  });
});
