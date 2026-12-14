import type * as MantineHooks from "@mantine/hooks";
import type { ReactNode } from "react";

import { renderWithProviders, screen, within } from "__support__/ui";
import { delay } from "__support__/utils";
import Visualization from "metabase/visualizations/components/Visualization";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
import type { VisualizationSettings } from "metabase-types/api";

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

type SetupOpts = {
  settings?: VisualizationSettings;
  error?: string;
  replacementContent?: ReactNode;
};

const setup = async ({
  settings = STATES_BY_PLAN_SETTINGS,
  error,
  replacementContent,
}: SetupOpts = {}) => {
  renderWithProviders(
    <Visualization
      rawSeries={[createSmallMultiplesSeries({ settings })]}
      error={error}
      replacementContent={
        replacementContent != null ? <>{replacementContent}</> : undefined
      }
      isDashboard
      showTitle
    />,
    { withRouter: true },
  );
  // ExplicitSize sets the chart dimensions on the tick after mounting.
  await delay(0);
};

const getCharts = () => screen.getAllByTestId("small-multiples-chart");

describe("Visualization of a card with small multiples", () => {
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
    await setup({ settings });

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

  it("draws one chart for a card whose settings name no column", async () => {
    await setup({
      settings: {
        "graph.dimensions": ["week", "state"],
        "graph.metrics": ["people"],
      },
    });

    expect(await screen.findByTestId("chart-container")).toBeInTheDocument();
    expect(screen.queryByTestId("small-multiples")).not.toBeInTheDocument();
  });

  it("shows a card's error once, in place of the charts", async () => {
    await setup({ error: "The query failed" });

    expect(screen.getAllByText("The query failed")).toHaveLength(1);
    expect(screen.queryByTestId("small-multiples")).not.toBeInTheDocument();
  });

  it("shows the content that replaces the chart once", async () => {
    await setup({ replacementContent: "Replacement" });

    expect(screen.getAllByText("Replacement")).toHaveLength(1);
    expect(screen.queryByTestId("small-multiples")).not.toBeInTheDocument();
  });
});
