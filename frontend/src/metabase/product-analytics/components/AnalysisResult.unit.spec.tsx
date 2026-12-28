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
        "graph.dimensions": ["__mb_periods"],
        "graph.metrics": ["__mb_people"],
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
      cols: [
        createMockColumn({ name: "__mb_people", base_type: "type/Integer" }),
      ],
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
      cols: [
        "__mb_cohort",
        "__mb_offset",
        "__mb_cohort_size",
        "__mb_retained",
      ].map((name) => createMockColumn({ name, base_type: "type/Integer" })),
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
  incompleteMessage?: string;
  isSetupOpen?: boolean;
  isDisplayOpen?: boolean;
};

const setup = (opts: SetupOpts) => {
  const onToggleDisplay = jest.fn<void, []>();
  const onOpenSetup = jest.fn<void, []>();
  const getResult = ({
    display = "bar",
    rawSeries = null,
    isRunning = false,
    error,
    incompleteMessage,
    isSetupOpen = false,
    isDisplayOpen = false,
  }: SetupOpts) => (
    <AnalysisResult
      title={TITLE}
      display={display}
      rawSeries={rawSeries}
      isRunning={isRunning}
      error={error}
      incompleteMessage={incompleteMessage}
      isSetupOpen={isSetupOpen}
      onOpenSetup={onOpenSetup}
      isDisplayOpen={isDisplayOpen}
      onToggleDisplay={onToggleDisplay}
    />
  );
  const { rerender } = renderWithProviders(getResult(opts));
  return {
    onToggleDisplay,
    onOpenSetup,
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

  describe("with setup to do", () => {
    const MESSAGE = "Pick at least one group to show.";

    it("says what to do in place of the result, and opens the setup panel", async () => {
      const { onOpenSetup } = setup({
        rawSeries: FIRST_RESULT,
        incompleteMessage: MESSAGE,
      });

      expect(
        screen.getByRole("heading", {
          name: "Finish setting up this analysis",
        }),
      ).toBeInTheDocument();
      expect(screen.getByText(MESSAGE)).toBeInTheDocument();
      expect(
        screen.queryByTestId("visualization-root"),
      ).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("button", { name: "Setup" }));

      expect(onOpenSetup).toHaveBeenCalledTimes(1);
    });

    it("has no button while the setup panel is open", () => {
      setup({ incompleteMessage: MESSAGE, isSetupOpen: true });

      expect(screen.getByText(MESSAGE)).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Setup" }),
      ).not.toBeInTheDocument();
    });

    it("doesn't show the error of an analysis that isn't set up", () => {
      setup({ incompleteMessage: MESSAGE, error: "The table is gone" });

      expect(screen.getByText(MESSAGE)).toBeInTheDocument();
      expect(screen.queryByText("The table is gone")).not.toBeInTheDocument();
    });
  });

  describe("cohort table", () => {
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
