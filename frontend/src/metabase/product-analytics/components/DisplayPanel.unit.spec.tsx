import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, within } from "__support__/ui";
import { color } from "metabase/ui/colors";
import { registerVisualizations } from "metabase/visualizations/register";
import type { RawSeries, VisualizationSettings } from "metabase-types/api";
import {
  createMockCard,
  createMockHabitDatasetData,
} from "metabase-types/api/mocks";

import type { ColorSlot } from "../analyses/types";

import { DisplayPanel, type DisplayPanelChart } from "./DisplayPanel";

registerVisualizations();

const DERIVED_SETTINGS: VisualizationSettings = {
  "graph.dimensions": ["periods"],
  "graph.metrics": ["people"],
  "graph.y_axis.title_text": "People",
};

const COLOR_SLOT: ColorSlot = {
  key: "series",
  label: "Color",
  color: color("accent0"),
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
  derivedSettings: DERIVED_SETTINGS,
  colorSlots,
});

type SetupOpts = {
  chart?: DisplayPanelChart | null;
};

const setup = ({ chart = createChart() }: SetupOpts = {}) => {
  const onChangeSettings = jest.fn<void, [VisualizationSettings]>();
  const onChangeColor = jest.fn<void, [string, string]>();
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
    expect(onChangeColor).toHaveBeenCalledWith("series", color("accent1"));
    expect(onChangeSettings).not.toHaveBeenCalled();
  });

  it("lists only the display options for an analysis without colors", () => {
    setup({ chart: createChart({ colorSlots: [] }) });

    expect(screen.queryByText("Color")).not.toBeInTheDocument();
    expect(getShowValuesToggle()).toBeInTheDocument();
  });

  it("closes", async () => {
    const { onClose } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Close" }));

    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
