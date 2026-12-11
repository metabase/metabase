import type * as MantineHooks from "@mantine/hooks";
import type { ComponentProps } from "react";

import { renderWithProviders, screen, within } from "__support__/ui";
import type Visualization from "metabase/visualizations/components/Visualization";
import { SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE } from "metabase/visualizations/lib/save-chart-image";
import { registerVisualizations } from "metabase/visualizations/register";
import type { ClickObject } from "metabase/visualizations/types";
import { MAX_SMALL_MULTIPLES, getChartSelector } from "metabase/viz-core";

import { SmallMultiplesVisualization } from "./SmallMultiplesVisualization";
import {
  PEOPLE_COLUMN,
  PLAN_COLUMN,
  STATES_BY_PLAN_SETTINGS,
  WEEK_COLUMN,
  createSmallMultiplesSeries,
} from "./test-utils";

type VisualizationProps = ComponentProps<typeof Visualization>;

const mockVisualization = jest.fn<void, [VisualizationProps]>();

jest.mock("metabase/visualizations/components/Visualization", () => ({
  __esModule: true,
  default: (props: VisualizationProps) => {
    mockVisualization(props);
    return <div data-testid="visualization" />;
  },
}));

jest.mock("@mantine/hooks", () => ({
  ...jest.requireActual<typeof MantineHooks>("@mantine/hooks"),
  useElementSize: () => ({ ref: jest.fn(), width: 800, height: 600 }),
}));

registerVisualizations();

const CLICKED: ClickObject = {
  value: 3,
  column: PEOPLE_COLUMN,
  dimensions: [{ column: WEEK_COLUMN, value: "Week 1" }],
};

const setup = (props: Partial<VisualizationProps> = {}) => {
  const rawSeries = [createSmallMultiplesSeries()];
  renderWithProviders(
    <SmallMultiplesVisualization rawSeries={rawSeries} {...props} />,
  );
  return { rawSeries };
};

/** The props each chart was last drawn with, in the order of the charts. */
const getChartsProps = () => [
  ...new Map(
    mockVisualization.mock.calls.map(([props]) => [props.rawSeries, props]),
  ).values(),
];

const getChartLabels = () =>
  screen
    .getAllByTestId("small-multiples-chart")
    .map((chart) => chart.textContent);

describe("SmallMultiplesVisualization", () => {
  beforeEach(() => {
    mockVisualization.mockClear();
  });

  describe("a card to draw as one chart", () => {
    it("draws a card without the setting with the props it was given", () => {
      const rawSeries = [createSmallMultiplesSeries({ settings: {} })];

      setup({ rawSeries, showTitle: true });

      expect(screen.getAllByTestId("visualization")).toHaveLength(1);
      expect(screen.queryByTestId("small-multiples")).not.toBeInTheDocument();
      expect(getChartsProps()).toEqual([{ rawSeries, showTitle: true }]);
    });

    it.each([
      { name: "an error", props: { error: "The query failed" } },
      {
        name: "content in place of the chart",
        props: { replacementContent: <div /> },
      },
    ])("leaves a card with $name to Visualization", ({ props }) => {
      const { rawSeries } = setup(props);

      expect(screen.queryByTestId("small-multiples")).not.toBeInTheDocument();
      expect(getChartsProps()).toEqual([{ rawSeries, ...props }]);
    });
  });

  describe("a chart per group", () => {
    it("draws each group's rows under the group's name", () => {
      setup();

      expect(getChartLabels()).toEqual(["Pro", "Free"]);
      expect(
        getChartsProps().map(({ rawSeries }) =>
          rawSeries?.map((series) => "data" in series && series.data.rows),
        ),
      ).toEqual([
        [
          [
            ["Pro", "Week 1", "new", 3],
            ["Pro", "Week 2", "new", 4],
            ["Pro", "Week 2", "dormant", 1],
          ],
        ],
        [
          [
            ["Free", "Week 1", "new", 5],
            ["Free", "Week 2", "returning", 6],
          ],
        ],
      ]);
    });

    it("gives every chart the settings of the whole result, and no title, legend or series toggle", () => {
      setup({ showTitle: true, canToggleSeriesVisibility: true });

      const [pro, free] = getChartsProps();
      expect(pro.settings?.["graph.dimensions"]).toEqual(["week", "state"]);
      expect(free.settings).toBe(pro.settings);
      expect(pro).toMatchObject({
        showTitle: false,
        hideLegend: true,
        canToggleSeriesVisibility: false,
      });
    });

    it("sizes each chart by itself, not by the card's grid size", () => {
      setup({ gridSize: { width: 4, height: 3 }, gridUnit: 12 });

      const [pro] = getChartsProps();
      expect(pro.gridSize).toBeUndefined();
      expect(pro.gridUnit).toBeUndefined();
    });

    it("says how many groups it left out", () => {
      const groupCount = MAX_SMALL_MULTIPLES + 3;
      const rows = Array.from({ length: groupCount }, (_, index) => [
        `Plan ${index}`,
        "Week 1",
        "new",
        index,
      ]);

      setup({ rawSeries: [createSmallMultiplesSeries({ rows })] });

      expect(getChartLabels()).toHaveLength(MAX_SMALL_MULTIPLES);
      expect(
        screen.getByText(
          `Showing the first ${MAX_SMALL_MULTIPLES} of ${groupCount} groups`,
        ),
      ).toBeInTheDocument();
    });

    it("says nothing about groups when it draws them all", () => {
      setup();

      expect(screen.queryByText(/Showing the first/)).not.toBeInTheDocument();
    });
  });

  describe("title and actions", () => {
    it("shows the card's title and actions once, above the charts", () => {
      setup({ showTitle: true, actionButtons: <button>Card menu</button> });

      expect(screen.getByText("States by plan")).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Card menu" }),
      ).toBeInTheDocument();
      expect(
        getChartsProps().map(({ actionButtons }) => actionButtons),
      ).toEqual([undefined, undefined]);
    });

    it("shows the actions without a title", () => {
      setup({ actionButtons: <button>Card menu</button> });

      expect(screen.queryByText("States by plan")).not.toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Card menu" }),
      ).toBeInTheDocument();
    });

    it("shows the card's filters once", () => {
      setup({ cardLevelFilters: <button>Card filter</button> });

      expect(
        screen.getByRole("button", { name: "Card filter" }),
      ).toBeInTheDocument();
      expect(
        getChartsProps().map(({ cardLevelFilters }) => cardLevelFilters),
      ).toEqual([undefined, undefined]);
    });

    it("opens the card from its title", async () => {
      const onChangeCardAndRun = jest.fn();
      const { rawSeries } = setup({ showTitle: true, onChangeCardAndRun });

      screen.getByText("States by plan").click();

      const [{ card }] = rawSeries;
      expect(onChangeCardAndRun).toHaveBeenCalledTimes(1);
      expect(onChangeCardAndRun).toHaveBeenCalledWith({
        nextCard: card,
        previousCard: card,
      });
    });
  });

  describe("legend", () => {
    it("shows one legend, with the series of the whole result", () => {
      setup();

      const legend = screen.getByLabelText("Legend");
      expect(
        within(legend)
          .getAllByTestId("legend-item")
          .map((item) => item.textContent),
      ).toEqual(["new", "dormant", "returning"]);
    });

    it.each([
      {
        name: "the groups are the chart's series",
        props: {
          rawSeries: [
            createSmallMultiplesSeries({
              settings: {
                ...STATES_BY_PLAN_SETTINGS,
                "graph.dimensions": ["week", "plan"],
              },
            }),
          ],
        },
      },
      { name: "the legend is hidden", props: { hideLegend: true } },
    ])("shows no legend when $name", ({ props }) => {
      setup(props);

      expect(getChartLabels()).toEqual(["Pro", "Free"]);
      expect(screen.queryByLabelText("Legend")).not.toBeInTheDocument();
    });
  });

  describe("clicks", () => {
    it("adds the chart's group to a click", () => {
      setup();

      const [pro, free] = getChartsProps();
      expect(pro.transformClickObject?.(CLICKED).dimensions).toEqual([
        { column: WEEK_COLUMN, value: "Week 1" },
        { column: PLAN_COLUMN, value: "Pro" },
      ]);
      expect(free.transformClickObject?.(CLICKED).dimensions).toContainEqual({
        column: PLAN_COLUMN,
        value: "Free",
      });
    });

    it("gives the card's transform a click that has the group already", () => {
      const transformClickObject = jest.fn(
        (clicked: ClickObject): ClickObject => ({ ...clicked, value: 30 }),
      );
      setup({ transformClickObject });

      const [pro] = getChartsProps();
      const transformed = pro.transformClickObject?.(CLICKED);

      expect(transformClickObject).toHaveBeenCalledTimes(1);
      expect(transformClickObject).toHaveBeenCalledWith({
        ...CLICKED,
        dimensions: [
          { column: WEEK_COLUMN, value: "Week 1" },
          { column: PLAN_COLUMN, value: "Pro" },
        ],
      });
      expect(transformed?.value).toBe(30);
    });
  });

  it("reports the warnings of every chart, each warning once", () => {
    const onUpdateWarnings = jest.fn();
    setup({ onUpdateWarnings });

    const [pro, free] = getChartsProps();
    pro.onUpdateWarnings?.(["Truncated"]);
    free.onUpdateWarnings?.(["Unaggregated", "Truncated"]);

    expect(onUpdateWarnings).toHaveBeenLastCalledWith([
      "Truncated",
      "Unaggregated",
    ]);
  });

  it("drops a chart's warnings when the chart reports none later", () => {
    const onUpdateWarnings = jest.fn();
    setup({ onUpdateWarnings });

    const [pro, free] = getChartsProps();
    pro.onUpdateWarnings?.(["Truncated"]);
    free.onUpdateWarnings?.(["Unaggregated"]);
    pro.onUpdateWarnings?.([]);

    expect(onUpdateWarnings).toHaveBeenLastCalledWith(["Unaggregated"]);
  });

  it("takes the rendered event from the first chart only", () => {
    const onVisualizationRendered = jest.fn();

    setup({ onVisualizationRendered });

    expect(
      getChartsProps().map((props) => props.onVisualizationRendered),
    ).toEqual([onVisualizationRendered, undefined]);
  });

  it("gives the image export the whole card, and marks the charts as content that scrolls", () => {
    const { rawSeries } = setup();

    const exported = document.querySelector(
      getChartSelector({ cardId: rawSeries[0].card.id }),
    );
    const scrollArea = exported?.querySelector(
      `[${SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE}]`,
    );

    expect(exported).toBe(screen.getByTestId("small-multiples"));
    expect(
      scrollArea?.querySelectorAll("[data-testid='small-multiples-chart']"),
    ).toHaveLength(2);
  });
});
