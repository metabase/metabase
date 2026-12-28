import userEvent from "@testing-library/user-event";
import type { ComponentType } from "react";

import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen } from "__support__/ui";
import type { SpecificDatePickerOperator } from "metabase/date-filters";
import * as LibAnalysis from "metabase-lib/analysis";
import type { ProductAnalysisGranularity } from "metabase-types/api";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import type { SetupSettingsProps } from "../analyses/types";
import {
  EVENTS_PROVIDER,
  createCohortsAnalysis,
  getBreakoutClause,
  getCohortsInfo,
} from "../test-utils";

import {
  CohortsAdvancedSettings,
  CohortsSetupSettings,
} from "./CohortsSetupSettings";

type SetupOpts = {
  Settings: ComponentType<SetupSettingsProps<"cohorts">>;
  granularity?: ProductAnalysisGranularity;
  dateRange?: LibAnalysis.AnalysisDateRange;
  changes?: LibAnalysis.AnalysisChanges<"cohorts">;
};

const SHOW_EMPTY_PERIODS = "Show periods after the last event";

const getSpecificDateRange = (
  operator: SpecificDatePickerOperator,
  values: Date[],
): LibAnalysis.AnalysisDateRange => ({
  type: "specific",
  operator,
  values,
  hasTime: false,
});

const setup = ({
  Settings,
  granularity = "week",
  dateRange,
  changes = {},
}: SetupOpts) => {
  const analysis = createCohortsAnalysis(ORDERS_ID, EVENTS_PROVIDER, {
    ...changes,
    granularity,
    ...(dateRange !== undefined && { date_range: dateRange }),
  });
  const onChange = jest.fn<void, [LibAnalysis.AnalysisChanges<"cohorts">]>();
  renderWithProviders(
    <Settings
      info={getCohortsInfo(analysis)}
      eventQuery={LibAnalysis.eventQuery(analysis)}
      onChange={onChange}
    />,
    {
      storeInitialState: createMockState({
        entities: createMockEntitiesState({
          databases: [createSampleDatabase()],
        }),
      }),
    },
  );
  return { onChange };
};

describe("CohortsAdvancedSettings", () => {
  it.each<ProductAnalysisGranularity>(["day", "week", "month"])(
    "names the return rules by the granularity: %s",
    (granularity) => {
      setup({ Settings: CohortsAdvancedSettings, granularity });

      expect(
        screen.getByRole("radio", { name: `In that ${granularity}` }),
      ).toBeChecked();
      expect(
        screen.getByRole("radio", { name: `In that ${granularity} or later` }),
      ).not.toBeChecked();
    },
  );

  it("changes the return rule", async () => {
    const { onChange } = setup({ Settings: CohortsAdvancedSettings });

    await userEvent.click(
      screen.getByRole("radio", { name: "In that week or later" }),
    );

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({
      "cohorts.return_rule": "or-later",
    });
  });

  it("offers the periods after the last event, off, and says when to turn them on", async () => {
    setup({ Settings: CohortsAdvancedSettings });

    expect(
      screen.getByRole("switch", { name: SHOW_EMPTY_PERIODS }),
    ).not.toBeChecked();

    await userEvent.hover(screen.getByRole("img", { name: "info icon" }));

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      /Turn this on to show the periods up to the end of the date range/,
    );
  });

  it("shows the periods after the last event", async () => {
    const { onChange } = setup({ Settings: CohortsAdvancedSettings });

    await userEvent.click(
      screen.getByRole("switch", { name: SHOW_EMPTY_PERIODS }),
    );

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({
      "cohorts.show_empty_periods": true,
    });
  });

  it.each([
    [
      "between two dates",
      getSpecificDateRange("between", [
        new Date(2022, 2, 1),
        new Date(2022, 11, 31),
      ]),
    ],
    ["on one day", getSpecificDateRange("=", [new Date(2022, 2, 1)])],
  ])(
    "offers the periods after the last event for a date range %s",
    (_name, dateRange) => {
      setup({ Settings: CohortsAdvancedSettings, dateRange });

      expect(
        screen.getByRole("switch", { name: SHOW_EMPTY_PERIODS }),
      ).toBeInTheDocument();
    },
  );

  it.each([
    ["no end", getSpecificDateRange(">", [new Date(2022, 2, 1)])],
    ["no start", getSpecificDateRange("<", [new Date(2022, 11, 31)])],
  ])(
    "doesn't offer the periods after the last event for a date range with %s, where the table always ends at the last event",
    (_name, dateRange) => {
      setup({ Settings: CohortsAdvancedSettings, dateRange });

      expect(
        screen.getByRole("radio", { name: "In that week" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("switch", { name: SHOW_EMPTY_PERIODS }),
      ).not.toBeInTheDocument();
    },
  );

  it("shows the table's percentages by default, with no lines or x-axis to pick", () => {
    setup({ Settings: CohortsAdvancedSettings });

    expect(screen.getByRole("radio", { name: "Percentages" })).toBeChecked();
    expect(
      screen.queryByRole("radiogroup", {
        name: "Which lines do you want to see?",
      }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("radiogroup", { name: "X-axis" }),
    ).not.toBeInTheDocument();
  });

  it("changes the values", async () => {
    const { onChange } = setup({ Settings: CohortsAdvancedSettings });

    await userEvent.click(screen.getByRole("radio", { name: "Counts" }));

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({ "cohorts.values": "count" });
  });

  it("lets the curves pick their lines and, for each cohort, the x-axis", async () => {
    const { onChange } = setup({
      Settings: CohortsAdvancedSettings,
      changes: { "cohorts.view": "curves" },
    });

    expect(screen.getByRole("radio", { name: "Each cohort" })).toBeChecked();
    expect(
      screen.getByRole("radio", { name: "Weeks since start" }),
    ).toBeChecked();

    await userEvent.click(screen.getByRole("radio", { name: "Average" }));
    await userEvent.click(screen.getByRole("radio", { name: "Date" }));

    expect(onChange).toHaveBeenCalledTimes(2);
    expect(onChange).toHaveBeenNthCalledWith(1, { "cohorts.lines": "average" });
    expect(onChange).toHaveBeenNthCalledWith(2, { "cohorts.x_axis": "date" });
  });

  it.each<ProductAnalysisGranularity>(["day", "month"])(
    "names the x-axis by the granularity: %s",
    (granularity) => {
      setup({
        Settings: CohortsAdvancedSettings,
        granularity,
        changes: { "cohorts.view": "curves" },
      });

      expect(
        screen.getByRole("radio", {
          name:
            granularity === "day" ? "Days since start" : "Months since start",
        }),
      ).toBeChecked();
    },
  );

  it('lets the curves by the "or later" rule pick the x-axis', () => {
    setup({
      Settings: CohortsAdvancedSettings,
      changes: {
        "cohorts.return_rule": "or-later",
        "cohorts.view": "curves",
        "cohorts.x_axis": "date",
      },
    });

    expect(screen.getByRole("radio", { name: "Date" })).toBeChecked();
  });

  it("has no x-axis to pick for the average", () => {
    setup({
      Settings: CohortsAdvancedSettings,
      changes: {
        "cohorts.lines": "average",
        "cohorts.view": "curves",
        "cohorts.x_axis": "date",
      },
    });

    expect(
      screen.getByRole("radiogroup", {
        name: "Which lines do you want to see?",
      }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("radiogroup", { name: "X-axis" }),
    ).not.toBeInTheDocument();
  });

  it("has no lines or x-axis to pick with a breakout", () => {
    setup({
      Settings: CohortsAdvancedSettings,
      changes: {
        "cohorts.view": "curves",
        breakout: getBreakoutClause(
          LibAnalysis.breakoutQuery(
            createCohortsAnalysis(ORDERS_ID, EVENTS_PROVIDER),
          ),
          "Product → Category",
        ),
      },
    });

    expect(
      screen.getByRole("radiogroup", {
        name: "What value do you want to see?",
      }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("radiogroup", {
        name: "Which lines do you want to see?",
      }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("radiogroup", { name: "X-axis" }),
    ).not.toBeInTheDocument();
  });
});

describe("CohortsSetupSettings", () => {
  it("shows the table by default", () => {
    setup({ Settings: CohortsSetupSettings });

    expect(screen.getByRole("radio", { name: "Table" })).toBeChecked();
    expect(
      screen.getByRole("radio", { name: "Retention curves" }),
    ).not.toBeChecked();
  });

  it("changes the view", async () => {
    const { onChange } = setup({ Settings: CohortsSetupSettings });

    await userEvent.click(
      screen.getByRole("radio", { name: "Retention curves" }),
    );

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({ "cohorts.view": "curves" });
  });

  it("leaves the values, the lines and the x-axis to the Advanced tab", () => {
    setup({
      Settings: CohortsSetupSettings,
      changes: { "cohorts.view": "curves" },
    });

    expect(
      screen.getByRole("radiogroup", { name: "How to display the cohorts" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("radio", { name: "Percentages" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("radio", { name: "Each cohort" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("radio", { name: "Weeks since start" }),
    ).not.toBeInTheDocument();
  });
});
