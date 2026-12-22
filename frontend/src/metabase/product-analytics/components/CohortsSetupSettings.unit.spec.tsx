import userEvent from "@testing-library/user-event";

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

import { createNewAnalysis } from "../new-analysis";
import { EVENTS_PROVIDER, getCohortsInfo } from "../test-utils";

import { CohortsAdvancedSettings } from "./CohortsSetupSettings";

type SetupOpts = {
  granularity?: ProductAnalysisGranularity;
  dateRange?: LibAnalysis.AnalysisDateRange;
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

const setup = ({ granularity = "week", dateRange }: SetupOpts = {}) => {
  const analysis = LibAnalysis.updateAnalysis(
    createNewAnalysis("cohorts", ORDERS_ID, EVENTS_PROVIDER),
    { granularity, ...(dateRange !== undefined && { date_range: dateRange }) },
  );
  const onChange = jest.fn<void, [LibAnalysis.AnalysisChanges<"cohorts">]>();
  renderWithProviders(
    <CohortsAdvancedSettings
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
      setup({ granularity });

      expect(
        screen.getByRole("radio", { name: `In that ${granularity}` }),
      ).toBeChecked();
      expect(
        screen.getByRole("radio", { name: `In that ${granularity} or later` }),
      ).not.toBeChecked();
    },
  );

  it("changes the return rule", async () => {
    const { onChange } = setup();

    await userEvent.click(
      screen.getByRole("radio", { name: "In that week or later" }),
    );

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({
      "cohorts.return_rule": "or-later",
    });
  });

  it("offers the periods after the last event, off, and says when to turn them on", async () => {
    setup();

    expect(
      screen.getByRole("switch", { name: SHOW_EMPTY_PERIODS }),
    ).not.toBeChecked();

    await userEvent.hover(screen.getByRole("img", { name: "info icon" }));

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      /Turn this on to show the periods up to the end of the date range/,
    );
  });

  it("shows the periods after the last event", async () => {
    const { onChange } = setup();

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
      setup({ dateRange });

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
      setup({ dateRange });

      expect(
        screen.getByRole("radio", { name: "In that week" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("switch", { name: SHOW_EMPTY_PERIODS }),
      ).not.toBeInTheDocument();
    },
  );
});
