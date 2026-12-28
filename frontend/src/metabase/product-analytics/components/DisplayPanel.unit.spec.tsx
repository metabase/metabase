import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, within } from "__support__/ui";
import { color } from "metabase/ui/colors";
import type { MetabaseAccentColorKey } from "metabase/ui/colors/types";
import { registerVisualizations } from "metabase/visualizations/register";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { RawSeries, VisualizationSettings } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
  createMockHabitDatasetData,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { LIFECYCLE_CONFIG } from "../analyses/lifecycle";
import type { ColorSlot } from "../analyses/types";
import { applyDisplaySettings } from "../display-settings";
import {
  EVENTS_PROVIDER,
  createLifecycleAnalysis,
  getBreakoutClause,
  getLifecycleInfo,
  getTableQuery,
} from "../test-utils";

import { DisplayPanel, type DisplayPanelChart } from "./DisplayPanel";

registerVisualizations();

const DERIVED_SETTINGS: VisualizationSettings = {
  "graph.dimensions": ["__mb_periods"],
  "graph.metrics": ["__mb_people"],
  "graph.y_axis.title_text": "People",
};

const COLOR_SLOT: ColorSlot = {
  key: "series",
  label: "Color",
  colorName: "accent0",
};

const SERIES: RawSeries = [
  {
    card: createMockCard({
      display: "bar",
      visualization_settings: DERIVED_SETTINGS,
    }),
    data: createMockHabitDatasetData(),
  },
];

const createChart = ({
  displaySettings = {},
  colorSlots = [COLOR_SLOT],
}: {
  displaySettings?: VisualizationSettings;
  colorSlots?: ColorSlot[];
} = {}): DisplayPanelChart => ({
  series: SERIES,
  settings: { ...displaySettings, ...DERIVED_SETTINGS },
  analysisSettings: {
    defaultSettings: {},
    derivedSettings: DERIVED_SETTINGS,
  },
  colorSlots,
});

const BROKEN_OUT_DERIVED_SETTINGS: VisualizationSettings = {
  ...DERIVED_SETTINGS,
  "graph.dimensions": ["__mb_periods", "__mb_breakout"],
};

const createBrokenOutChart = (
  displaySettings: VisualizationSettings = {},
): DisplayPanelChart => {
  const analysisSettings = {
    defaultSettings: { "small_multiples.column": "__mb_breakout" },
    derivedSettings: BROKEN_OUT_DERIVED_SETTINGS,
  };
  const settings = applyDisplaySettings(analysisSettings, displaySettings);
  return {
    series: [
      {
        card: createMockCard({
          type: "product-analysis",
          display: "bar",
          visualization_settings: settings,
        }),
        data: createMockDatasetData({
          cols: [
            createMockColumn({ name: "__mb_breakout", base_type: "type/Text" }),
            createMockColumn({
              name: "__mb_periods",
              base_type: "type/Integer",
            }),
            createMockColumn({
              name: "__mb_people",
              base_type: "type/Integer",
            }),
          ],
          rows: [
            ["Free", 1, 10],
            ["Pro", 1, 5],
          ],
        }),
      },
    ],
    settings,
    analysisSettings,
    colorSlots: [],
  };
};

const createLifecycleChart = ({
  isBrokenOut = false,
}: { isBrokenOut?: boolean } = {}): DisplayPanelChart => {
  const info = getLifecycleInfo(
    createLifecycleAnalysis(ORDERS_ID, EVENTS_PROVIDER, {
      breakout: isBrokenOut
        ? getBreakoutClause(
            getTableQuery(SAMPLE_PROVIDER, ORDERS_ID),
            "Product → Category",
          )
        : null,
    }),
  );
  const analysisSettings = {
    defaultSettings: LIFECYCLE_CONFIG.getDefaultDisplaySettings(info),
    derivedSettings: LIFECYCLE_CONFIG.getVizSettings(info),
  };
  const settings = applyDisplaySettings(analysisSettings, {});
  return {
    series: [
      {
        card: createMockCard({
          type: "product-analysis",
          display: "bar",
          visualization_settings: settings,
        }),
        data: createMockDatasetData({
          cols: [
            createMockColumn({ name: "__mb_breakout", base_type: "type/Text" }),
            createMockColumn({
              name: "__mb_period",
              base_type: "type/DateTime",
            }),
            createMockColumn({ name: "__mb_state", base_type: "type/Text" }),
            createMockColumn({ name: "__mb_value", base_type: "type/Integer" }),
          ],
          rows: [
            ["Gadget", "2026-01-05T00:00:00Z", "new", 10],
            ["Gadget", "2026-01-05T00:00:00Z", "dormant", -5],
          ],
        }),
      },
    ],
    settings,
    analysisSettings,
    colorSlots: LIFECYCLE_CONFIG.getColorSlots(info),
  };
};

const getStackSeriesToggle = () =>
  screen.getByRole("switch", { name: "Stack series" });

type SetupOpts = {
  chart?: DisplayPanelChart | null;
};

const setup = ({ chart = createChart() }: SetupOpts = {}) => {
  const onChangeSettings = jest.fn<void, [VisualizationSettings]>();
  const onChangeColor = jest.fn<void, [string, MetabaseAccentColorKey]>();
  const onClose = jest.fn<void, []>();
  renderWithProviders(
    <DisplayPanel
      chart={chart}
      onChangeSettings={onChangeSettings}
      onChangeColor={onChangeColor}
      onClose={onClose}
    />,
  );
  return { onChangeSettings, onChangeColor, onClose };
};

const getPanel = () => screen.getByRole("region", { name: "Chart settings" });

const getShowValuesToggle = () =>
  screen.getByRole("switch", { name: "Show values on data points" });

describe("DisplayPanel", () => {
  it("says the options come with the chart's result until there is one", () => {
    setup({ chart: null });

    expect(
      within(getPanel()).getByRole("heading", { name: "Chart settings" }),
    ).toBeInTheDocument();
    expect(
      screen.getByText("Display options appear once the chart has results."),
    ).toBeInTheDocument();
    expect(screen.queryByText("Color")).not.toBeInTheDocument();
  });

  it("lists the analysis's colors, then the chart's display options", () => {
    setup();

    const widgets = screen.getAllByTestId(/^chart-settings-widget-/);
    expect(widgets[0]).toHaveAttribute(
      "data-testid",
      "chart-settings-widget-color.series",
    );
    expect(within(widgets[0]).getByText("Color")).toBeInTheDocument();
    expect(getShowValuesToggle()).not.toBeChecked();
    expect(screen.getByText("Goal line")).toBeInTheDocument();
  });

  it("leaves out the chart's data and axes settings", () => {
    setup();

    expect(screen.queryByRole("tab")).not.toBeInTheDocument();
    expect(screen.queryByText("X-axis")).not.toBeInTheDocument();
    expect(screen.queryByText("Y-axis")).not.toBeInTheDocument();
    expect(screen.queryByText("Show lines and marks")).not.toBeInTheDocument();
  });

  it("reports only the setting the user changed", async () => {
    const { onChangeSettings } = setup();

    await userEvent.click(getShowValuesToggle());

    expect(onChangeSettings).toHaveBeenCalledTimes(1);
    expect(onChangeSettings).toHaveBeenCalledWith({
      "graph.show_values": true,
    });
  });

  it("keeps the user's earlier changes when another setting changes", async () => {
    const { onChangeSettings } = setup({
      chart: createChart({ displaySettings: { "graph.show_goal": true } }),
    });

    await userEvent.click(getShowValuesToggle());

    expect(onChangeSettings).toHaveBeenCalledWith({
      "graph.show_goal": true,
      "graph.show_values": true,
    });
  });

  it("shows an option the user turned on as on", () => {
    setup({
      chart: createChart({ displaySettings: { "graph.show_values": true } }),
    });

    expect(getShowValuesToggle()).toBeChecked();
  });

  it("reports an option the user turned back off", async () => {
    const { onChangeSettings } = setup({
      chart: createChart({ displaySettings: { "graph.show_values": true } }),
    });

    await userEvent.click(getShowValuesToggle());

    expect(onChangeSettings).toHaveBeenCalledTimes(1);
    expect(onChangeSettings).toHaveBeenCalledWith({
      "graph.show_values": false,
    });
  });

  it("reports a picked color by its slot", async () => {
    const { onChangeColor, onChangeSettings } = setup();

    await userEvent.click(screen.getByLabelText(color("accent0")));
    const popover = await screen.findByRole("dialog");
    await userEvent.click(within(popover).getByLabelText(color("accent1")));

    expect(onChangeColor).toHaveBeenCalledTimes(1);
    expect(onChangeColor).toHaveBeenCalledWith("series", "accent1");
    expect(onChangeSettings).not.toHaveBeenCalled();
  });

  it("lists only the display options for an analysis without colors", () => {
    setup({ chart: createChart({ colorSlots: [] }) });

    expect(screen.queryByText("Color")).not.toBeInTheDocument();
    expect(getShowValuesToggle()).toBeInTheDocument();
  });

  it("puts a broken-out analysis's groups in one chart", async () => {
    const { onChangeSettings } = setup({ chart: createBrokenOutChart() });

    expect(getStackSeriesToggle()).toBeChecked();
    expect(screen.queryByText("Stacking")).not.toBeInTheDocument();

    await userEvent.click(getStackSeriesToggle());

    expect(onChangeSettings).toHaveBeenCalledTimes(1);
    expect(onChangeSettings).toHaveBeenCalledWith({
      "small_multiples.column": null,
    });
  });

  it("goes back to a chart per group, as the analysis started", async () => {
    const { onChangeSettings } = setup({
      chart: createBrokenOutChart({ "small_multiples.column": null }),
    });

    expect(getStackSeriesToggle()).not.toBeChecked();
    expect(screen.getByText("Stacking")).toBeInTheDocument();

    await userEvent.click(getStackSeriesToggle());

    expect(onChangeSettings).toHaveBeenCalledTimes(1);
    expect(onChangeSettings).toHaveBeenCalledWith({});
  });

  it("offers a Lifecycle analysis every kind of stacking but 100%", () => {
    setup({ chart: createLifecycleChart() });

    expect(screen.getByRole("radio", { name: "Don't stack" })).toBeEnabled();
    expect(screen.getByRole("radio", { name: "Stack" })).toBeChecked();
    expect(
      screen.queryByRole("radio", { name: "Stack - 100%" }),
    ).not.toBeInTheDocument();
    expect(getStackSeriesToggle()).not.toBeChecked();
  });

  it("keeps a broken-out Lifecycle analysis at a chart per group", () => {
    setup({ chart: createLifecycleChart({ isBrokenOut: true }) });

    expect(getShowValuesToggle()).toBeInTheDocument();
    expect(
      screen.queryByRole("switch", { name: "Stack series" }),
    ).not.toBeInTheDocument();
  });

  it("closes", async () => {
    const { onClose } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Close" }));

    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
