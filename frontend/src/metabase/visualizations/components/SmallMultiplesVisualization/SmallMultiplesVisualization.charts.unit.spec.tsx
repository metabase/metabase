import type * as MantineHooks from "@mantine/hooks";

import { renderWithProviders, screen, within } from "__support__/ui";
import { delay } from "__support__/utils";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
import type { VisualizationSettings } from "metabase-types/api";

import { SmallMultiplesVisualization } from "./SmallMultiplesVisualization";
import {
  STATES_BY_PLAN_SETTINGS,
  createSmallMultiplesSeries,
} from "./test-utils";

jest.mock("@mantine/hooks", () => ({
  ...jest.requireActual<typeof MantineHooks>("@mantine/hooks"),
  useElementSize: () => ({ ref: jest.fn(), width: 800, height: 600 }),
}));

registerVisualizations();

beforeAll(() => loadVisualizationComponents(["bar"]));

const setup = async (settings: VisualizationSettings) => {
  renderWithProviders(
    <SmallMultiplesVisualization
      rawSeries={[createSmallMultiplesSeries({ settings })]}
      isDashboard
      showTitle
    />,
    { withRouter: true },
  );
  // ExplicitSize sets the chart dimensions on the tick after mounting.
  await delay(0);
};

const getCharts = () => screen.getAllByTestId("small-multiples-chart");

describe("SmallMultiplesVisualization with real charts", () => {
  it.each([
    { name: "a third column", settings: STATES_BY_PLAN_SETTINGS },
    {
      name: "the chart's series",
      settings: {
        ...STATES_BY_PLAN_SETTINGS,
        "graph.dimensions": ["week", "plan"],
      },
    },
    {
      name: "a third column of a stacked chart with Stack series on",
      settings: {
        ...STATES_BY_PLAN_SETTINGS,
        "stackable.stack_type": "stacked" as const,
        "graph.split_panels": true,
      },
    },
  ])("draws a bar chart per group of $name", async ({ settings }) => {
    await setup(settings);

    const charts = getCharts();
    expect(charts).toHaveLength(2);
    for (const chart of charts) {
      expect(
        await within(chart).findByTestId("chart-container"),
      ).toBeInTheDocument();
      expect(within(chart).queryByLabelText("Legend")).not.toBeInTheDocument();
    }
    expect(screen.getAllByText("States by plan")).toHaveLength(1);
  });
});
