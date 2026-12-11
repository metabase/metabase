import userEvent from "@testing-library/user-event";
import Color from "color";

import { renderWithProviders, screen, within } from "__support__/ui";
import { registerVisualizations } from "metabase/visualizations/register";
import type { VisualizationProps } from "metabase/visualizations/types";
import { createMockVisualizationProps } from "metabase/visualizations/types/mocks";
import { getComputedSettingsForSeries } from "metabase/viz-core";
import type {
  DatasetColumn,
  RowValues,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockNumericColumn,
  createMockSingleSeries,
} from "metabase-types/api/mocks";

import { CohortTable } from "./CohortTable";

registerVisualizations();

const COLUMNS = [
  createMockColumn({
    name: "cohort",
    display_name: "Cohort",
    base_type: "type/DateTime",
    effective_type: "type/DateTime",
    unit: "week",
  }),
  createMockNumericColumn({ name: "offset", display_name: "Offset" }),
  createMockNumericColumn({ name: "cohort_size", display_name: "Cohort size" }),
  createMockNumericColumn({ name: "retained", display_name: "Retained" }),
  createMockNumericColumn({ name: "avg_events", display_name: "Avg events" }),
];

const JANUARY = "2026-01-04T00:00:00Z";
const FEBRUARY = "2026-02-01T00:00:00Z";

const ROWS: RowValues[] = [
  [JANUARY, 0, 1200, 1200, 4],
  [JANUARY, 1, 1200, 600, 2.5],
  [JANUARY, 2, 1200, 400, null],
  [FEBRUARY, 0, 2000, 2000, 3],
  [FEBRUARY, 1, 2000, 300, 1],
];

type SetupOpts = {
  cols?: DatasetColumn[];
  rows?: RowValues[];
  settings?: VisualizationSettings;
  isClickable?: boolean;
};

const setup = ({
  cols = COLUMNS,
  rows = ROWS,
  settings = {},
  isClickable = false,
}: SetupOpts = {}) => {
  const onVisualizationClick: jest.MockedFunction<
    VisualizationProps["onVisualizationClick"]
  > = jest.fn();
  const onHoverChange: jest.MockedFunction<
    VisualizationProps["onHoverChange"]
  > = jest.fn();
  const onRender: jest.MockedFunction<VisualizationProps["onRender"]> =
    jest.fn();
  const visualizationIsClickable = jest.fn<
    boolean,
    Parameters<VisualizationProps["visualizationIsClickable"]>
  >(() => isClickable);
  const series = createMockSingleSeries(
    createMockCard({ display: "cohort", visualization_settings: settings }),
    createMockDataset({ data: createMockDatasetData({ cols, rows }) }),
  );

  const props = createMockVisualizationProps({
    series: [series],
    rawSeries: [series],
    settings: getComputedSettingsForSeries([series]),
    visualizationIsClickable,
    onRender,
    onVisualizationClick,
    onHoverChange,
  });
  const { unmount, rerender } = renderWithProviders(<CohortTable {...props} />);

  return {
    onVisualizationClick,
    onHoverChange,
    onRender,
    visualizationIsClickable,
    unmount,
    rerender: () => rerender(<CohortTable {...props} />),
  };
};

const getRow = (name: RegExp) => screen.getByRole("row", { name });

const getCellTexts = (row: HTMLElement) =>
  within(row)
    .getAllByRole("cell")
    .map((cell) => cell.textContent);

describe("CohortTable", () => {
  it("shows a column for the cohort, the initial count and each period", () => {
    setup();

    expect(
      screen.getAllByRole("columnheader").map((header) => header.textContent),
    ).toEqual(["Cohort", "Initial count", "Week 0", "Week 1", "Week 2"]);
  });

  it("shows a row per cohort, with its initial count and its percentages", () => {
    setup();

    expect(getCellTexts(getRow(/January 4/))).toEqual([
      "1,200",
      "100%",
      "50%",
      "33.3%",
    ]);
    expect(
      screen.getAllByRole("rowheader").map((header) => header.textContent),
    ).toEqual(["January 4, 2026", "February 1, 2026"]);
  });

  it("leaves a cell blank where the cohort hasn't reached the period", () => {
    setup();

    expect(getCellTexts(getRow(/February 1/))).toEqual([
      "2,000",
      "100%",
      "15%",
      "",
    ]);
  });

  it("names a period by its number when the cohort has no time unit", () => {
    setup({
      cols: [
        createMockColumn({ name: "cohort", display_name: "Plan" }),
        ...COLUMNS.slice(1),
      ],
      rows: [["Pro", 0, 10, 10, null]],
    });

    expect(screen.getByRole("columnheader", { name: "0" })).toBeInTheDocument();
    expect(screen.getByRole("rowheader", { name: "Pro" })).toBeInTheDocument();
  });

  it("says there are no results for an empty result", () => {
    setup({ rows: [] });

    expect(screen.getByText("No results")).toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  it("doesn't render its cells again when the host renders it again", () => {
    const { visualizationIsClickable, rerender } = setup();
    // The table asks this once for each cell it renders.
    visualizationIsClickable.mockClear();

    rerender();

    expect(visualizationIsClickable).not.toHaveBeenCalled();
  });

  describe("warnings", () => {
    it("explains the blank cells of cohorts that haven't reached a period", () => {
      const { onRender } = setup();

      expect(onRender).toHaveBeenLastCalledWith({
        warnings: [
          "Later cohorts have had less time to come back, so their later periods are blank. That is not missing data.",
        ],
      });
    });

    it("reports them again on every render, since the host forgets them", () => {
      const { onRender, rerender } = setup();
      onRender.mockClear();

      rerender();

      expect(onRender).toHaveBeenLastCalledWith({
        warnings: [expect.stringContaining("Later cohorts")],
      });
    });

    it("has nothing to explain when every cohort has reached every period", () => {
      const { onRender } = setup({ rows: ROWS.slice(0, 3) });

      expect(onRender).toHaveBeenLastCalledWith({ warnings: [] });
    });
  });

  describe("settings", () => {
    it("shows counts", () => {
      setup({ settings: { "cohort.value_format": "counts" } });

      expect(getCellTexts(getRow(/January 4/))).toEqual([
        "1,200",
        "1,200",
        "600",
        "400",
      ]);
    });

    it("shows percentages for a stored value format it doesn't know", () => {
      setup({ settings: { "cohort.value_format": "ratio" } });

      expect(getCellTexts(getRow(/January 4/))).toContain("50%");
    });

    it("hides the initial count", () => {
      setup({ settings: { "cohort.show_initial_count": false } });

      expect(
        screen.queryByRole("columnheader", { name: "Initial count" }),
      ).not.toBeInTheDocument();
      expect(getCellTexts(getRow(/January 4/))).toEqual([
        "100%",
        "50%",
        "33.3%",
      ]);
    });

    it("shades a cell against the whole table, or against its own column", () => {
      const getOpacity = (cell: HTMLElement) =>
        Color(cell.style.background).alpha();
      const getWeekOneCell = () =>
        within(getRow(/January 4/)).getAllByRole("cell")[2];

      const { unmount } = setup({
        settings: { "cohort.color_scale": "table" },
      });
      const tableOpacity = getOpacity(getWeekOneCell());
      unmount();
      setup({ settings: { "cohort.color_scale": "column" } });

      expect(tableOpacity).toBeCloseTo(0.53);
      expect(getOpacity(getWeekOneCell())).toBe(1);
    });
  });

  describe("clicks", () => {
    it("sends the clicked cell's cohort and period", async () => {
      const { onVisualizationClick } = setup({ isClickable: true });

      const cell = screen.getByRole("button", {
        name: /January 4.*Week 1: 50%/,
      });
      await userEvent.click(cell);

      expect(onVisualizationClick).toHaveBeenCalledTimes(1);
      expect(onVisualizationClick).toHaveBeenCalledWith({
        value: 600,
        column: COLUMNS[3],
        dimensions: [
          { column: COLUMNS[0], value: JANUARY },
          { column: COLUMNS[1], value: 1 },
        ],
        data: [
          { col: COLUMNS[0], value: JANUARY },
          { col: COLUMNS[1], value: 1 },
          { col: COLUMNS[3], value: 600 },
        ],
        element: cell,
      });
    });

    it("can be reached and clicked from the keyboard", async () => {
      const { onVisualizationClick } = setup({ isClickable: true });

      await userEvent.tab();
      expect(
        screen.getByRole("button", { name: /January 4.*Week 0: 100%/ }),
      ).toHaveFocus();
      await userEvent.keyboard("{Enter}");

      expect(onVisualizationClick).toHaveBeenCalledTimes(1);
    });

    it("has no buttons when a click would do nothing", () => {
      setup({ isClickable: false });

      expect(screen.queryByRole("button")).not.toBeInTheDocument();
    });
  });

  describe("tooltip", () => {
    const TOOLTIP_SETTINGS = {
      "cohort.tooltip_columns": [
        { name: "avg_events", title: "Events per returning person" },
      ],
    };

    it("describes the hovered cell, and clears when the pointer leaves", async () => {
      const { onHoverChange } = setup({ settings: TOOLTIP_SETTINGS });
      const cell = within(getRow(/January 4/)).getByText("50%");

      await userEvent.hover(cell);

      expect(onHoverChange).toHaveBeenLastCalledWith({
        element: cell,
        data: [
          { key: "Cohort", value: JANUARY, col: COLUMNS[0] },
          { key: "Week 1", value: "50%", col: null },
          { key: "Events per returning person", value: 2.5, col: COLUMNS[4] },
        ],
      });

      await userEvent.unhover(cell);

      expect(onHoverChange).toHaveBeenLastCalledWith(null);
    });

    it("leaves out a tooltip line that has no value", async () => {
      const { onHoverChange } = setup({ settings: TOOLTIP_SETTINGS });

      await userEvent.hover(within(getRow(/January 4/)).getByText("33.3%"));

      expect(onHoverChange.mock.lastCall?.[0]?.data).toHaveLength(2);
    });

    it("describes a cell that gets the keyboard focus", async () => {
      const { onHoverChange } = setup({ isClickable: true });

      await userEvent.tab();

      expect(onHoverChange).toHaveBeenLastCalledWith(
        expect.objectContaining({
          data: [
            { key: "Cohort", value: JANUARY, col: COLUMNS[0] },
            { key: "Week 0", value: "100%", col: null },
          ],
        }),
      );
    });
  });
});
