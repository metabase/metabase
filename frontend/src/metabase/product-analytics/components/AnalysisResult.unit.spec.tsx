import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, within } from "__support__/ui";
import { createSmallMultiplesSeries } from "metabase/visualizations/components/SmallMultiplesVisualization/test-utils";
import { registerVisualizations } from "metabase/visualizations/register";
import type { CardDisplayType, RawSeries } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
  createMockHabitDatasetData,
} from "metabase-types/api/mocks";

import { AnalysisResult } from "./AnalysisResult";

registerVisualizations();

const TITLE = "How many days did people show up?";

const RAW_SERIES: RawSeries = [
  {
    card: createMockCard({
      display: "bar",
      visualization_settings: {
        "graph.dimensions": ["periods"],
        "graph.metrics": ["people"],
      },
    }),
    data: createMockHabitDatasetData(),
  },
];

/** A result whose value renders as text, so tests can tell results apart. */
const createScalarSeries = (value: number): RawSeries => [
  {
    card: createMockCard({ display: "scalar" }),
    data: createMockDatasetData({
      cols: [createMockColumn({ name: "people", base_type: "type/Integer" })],
      rows: [[value]],
    }),
  },
];

const FIRST_RESULT = createScalarSeries(111);
const SECOND_RESULT = createScalarSeries(222);

/** A cohort table's result, where the second cohort hasn't reached week 1. */
const COHORTS_SERIES: RawSeries = [
  {
    card: createMockCard({ display: "cohort" }),
    data: createMockDatasetData({
      cols: ["cohort", "offset", "cohort_size", "retained"].map((name) =>
        createMockColumn({ name, base_type: "type/Integer" }),
      ),
      rows: [
        [1, 0, 10, 10],
        [1, 1, 10, 5],
        [2, 0, 20, 20],
      ],
    }),
  },
];

type SetupOpts = {
  display?: CardDisplayType;
  rawSeries?: RawSeries | null;
  isRunning?: boolean;
  error?: string;
  isDisplayOpen?: boolean;
};

const setup = (opts: SetupOpts) => {
  const onToggleDisplay = jest.fn<void, []>();
  const getResult = ({
    display = "bar",
    rawSeries = null,
    isRunning = false,
    error,
    isDisplayOpen = false,
  }: SetupOpts) => (
    <AnalysisResult
      title={TITLE}
      display={display}
      rawSeries={rawSeries}
      isRunning={isRunning}
      error={error}
      isDisplayOpen={isDisplayOpen}
      onToggleDisplay={onToggleDisplay}
    />
  );
  const { rerender } = renderWithProviders(getResult(opts));
  return {
    onToggleDisplay,
    rerender: (newOpts: SetupOpts) => rerender(getResult(newOpts)),
  };
};

describe("AnalysisResult", () => {
  it("shows a skeleton while the analysis runs", () => {
    setup({ isRunning: true });

    expect(screen.getByRole("heading", { name: TITLE })).toBeInTheDocument();
    expect(screen.getByTestId("analysis-result-skeleton")).toBeInTheDocument();
    expect(screen.queryByTestId("visualization-root")).not.toBeInTheDocument();
  });

  it("shows the chart once there's a result", async () => {
    setup({ rawSeries: RAW_SERIES });

    expect(await screen.findByTestId("visualization-root")).toBeInTheDocument();
    expect(
      screen.queryByTestId("analysis-result-skeleton"),
    ).not.toBeInTheDocument();
  });

  it("shows one chart for a result without small multiples", async () => {
    setup({ rawSeries: RAW_SERIES });

    expect(await screen.findByTestId("visualization-root")).toBeInTheDocument();
    expect(screen.queryByTestId("small-multiples")).not.toBeInTheDocument();
  });

  it("shows a chart per group for a result with small multiples", () => {
    setup({ rawSeries: [createSmallMultiplesSeries()] });

    expect(screen.getByTestId("small-multiples")).toBeInTheDocument();
  });

  it("shows the last run's chart under a running overlay while it reruns", async () => {
    const { rerender } = setup({ rawSeries: FIRST_RESULT });
    expect(await screen.findByText("111")).toBeInTheDocument();

    rerender({ rawSeries: FIRST_RESULT, isRunning: true });
    expect(screen.getByText("111")).toBeInTheDocument();
    expect(screen.getByText("Doing science...")).toBeInTheDocument();
    expect(
      screen.queryByTestId("analysis-result-skeleton"),
    ).not.toBeInTheDocument();

    rerender({ rawSeries: SECOND_RESULT });
    expect(await screen.findByText("222")).toBeInTheDocument();
    expect(screen.queryByText("111")).not.toBeInTheDocument();
    expect(screen.queryByText("Doing science...")).not.toBeInTheDocument();
  });

  it("shows a skeleton for a rerun with no last chart to show", async () => {
    const { rerender } = setup({ rawSeries: FIRST_RESULT });
    expect(await screen.findByText("111")).toBeInTheDocument();

    rerender({ error: "The table is gone" });
    expect(screen.getByText("The table is gone")).toBeInTheDocument();
    expect(screen.queryByTestId("visualization-root")).not.toBeInTheDocument();

    rerender({ isRunning: true });
    expect(screen.queryByText("111")).not.toBeInTheDocument();
    expect(screen.getByTestId("analysis-result-skeleton")).toBeInTheDocument();
  });

  it("shows why the analysis failed", () => {
    setup({ error: "The table is gone" });

    expect(screen.getByText("The table is gone")).toBeInTheDocument();
    expect(screen.queryByTestId("visualization-root")).not.toBeInTheDocument();
  });

  describe("cohort table", () => {
    it("starts the title where the table's first column starts", async () => {
      setup({ display: "cohort", rawSeries: COHORTS_SERIES });
      await screen.findByRole("table", { name: "Cohorts" });

      expect(screen.getByRole("heading", { name: TITLE })).toHaveStyle({
        paddingLeft: "1rem",
      });
    });

    it("warns that the result was cut, and not about the blank cells of a cohort that hasn't reached a period", async () => {
      const [{ card, data }] = COHORTS_SERIES;
      setup({
        display: "cohort",
        rawSeries: [{ card, data: { ...data, rows_truncated: 3 } }],
      });

      await userEvent.hover(await screen.findByLabelText("warning icon"));

      const tooltip = await screen.findByRole("tooltip");
      expect(within(tooltip).getAllByRole("listitem")).toHaveLength(1);
      expect(
        within(tooltip).getByText("Data truncated to 3 rows."),
      ).toBeInTheDocument();
    });
  });

  describe("display options", () => {
    it("can't be shown before there's a result", () => {
      setup({ isRunning: true });

      expect(
        screen.getByRole("button", { name: "Show display options" }),
      ).toBeDisabled();
    });

    it("can be shown once there's a result", async () => {
      const { onToggleDisplay } = setup({ rawSeries: RAW_SERIES });

      const button = screen.getByRole("button", {
        name: "Show display options",
      });
      expect(button).toHaveAttribute("aria-pressed", "false");
      await userEvent.click(button);

      expect(onToggleDisplay).toHaveBeenCalledTimes(1);
    });

    it("can still be shown while the analysis reruns", async () => {
      setup({ rawSeries: FIRST_RESULT, isRunning: true });
      expect(await screen.findByText("111")).toBeInTheDocument();

      expect(
        screen.getByRole("button", { name: "Show display options" }),
      ).toBeEnabled();
    });

    it("can be hidden when the result is gone", async () => {
      const { onToggleDisplay } = setup({
        error: "The table is gone",
        isDisplayOpen: true,
      });

      const button = screen.getByRole("button", {
        name: "Hide display options",
      });
      expect(button).toHaveAttribute("aria-pressed", "true");
      await userEvent.click(button);

      expect(onToggleDisplay).toHaveBeenCalledTimes(1);
    });
  });
});
