import userEvent from "@testing-library/user-event";

import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen } from "__support__/ui";
import * as LibAnalysis from "metabase-lib/analysis";
import type { ProductAnalysisGranularity } from "metabase-types/api";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  EVENTS_PROVIDER,
  createCohortsAnalysis,
  getBreakoutClause,
  getCohortsInfo,
} from "../test-utils";

import { CohortsSetupSettings } from "./CohortsSetupSettings";

type SetupOpts = {
  granularity?: ProductAnalysisGranularity;
  changes?: LibAnalysis.AnalysisChanges<"cohorts">;
};

const setup = ({ granularity = "week", changes = {} }: SetupOpts = {}) => {
  const analysis = createCohortsAnalysis(ORDERS_ID, EVENTS_PROVIDER, {
    ...changes,
    granularity,
  });
  const onChange = jest.fn<void, [LibAnalysis.AnalysisChanges<"cohorts">]>();
  renderWithProviders(
    <CohortsSetupSettings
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

describe("CohortsSetupSettings", () => {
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

  it("shows the table by default, with its values, and no lines or x-axis to pick", () => {
    setup();

    expect(screen.getByRole("radio", { name: "Table" })).toBeChecked();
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

  it.each<[string, string, LibAnalysis.AnalysisChanges<"cohorts">]>([
    ["the view", "Retention curves", { "cohorts.view": "curves" }],
    ["the values", "Counts", { "cohorts.values": "count" }],
  ])("changes %s", async (_name, label, change) => {
    const { onChange } = setup();

    await userEvent.click(screen.getByRole("radio", { name: label }));

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith(change);
  });

  it("lets the curves pick their lines and, for each cohort, the x-axis", async () => {
    const { onChange } = setup({ changes: { "cohorts.view": "curves" } });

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
      setup({ granularity, changes: { "cohorts.view": "curves" } });

      expect(
        screen.getByRole("radio", {
          name:
            granularity === "day" ? "Days since start" : "Months since start",
        }),
      ).toBeChecked();
    },
  );

  it.each<[string, LibAnalysis.AnalysisChanges<"cohorts">]>([
    ["the average", { "cohorts.lines": "average" }],
    ['the "or later" rule', { "cohorts.return_rule": "or-later" }],
  ])("has no x-axis to pick for %s", (_name, changes) => {
    setup({
      changes: {
        ...changes,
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
      screen.getByRole("radio", { name: "Retention curves" }),
    ).toBeChecked();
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
