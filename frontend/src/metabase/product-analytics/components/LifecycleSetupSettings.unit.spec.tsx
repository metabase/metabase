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
  createLifecycleAnalysis,
  getLifecycleInfo,
} from "../test-utils";

import { LifecycleSetupSettings } from "./LifecycleSetupSettings";

type SetupOpts = {
  changes?: LibAnalysis.AnalysisChanges<"lifecycle">;
};

const setup = ({ changes }: SetupOpts = {}) => {
  const analysis = createLifecycleAnalysis(ORDERS_ID, EVENTS_PROVIDER, changes);
  const onChange = jest.fn<void, [LibAnalysis.AnalysisChanges<"lifecycle">]>();
  renderWithProviders(
    <LifecycleSetupSettings
      info={getLifecycleInfo(analysis)}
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

describe("LifecycleSetupSettings", () => {
  it.each<[ProductAnalysisGranularity, string]>([
    ["day", "Inactive one day, but active the day before."],
    ["week", "Inactive one week, but active the week before."],
    ["month", "Inactive one month, but active the month before."],
  ])(
    "describes the groups by the granularity: %s",
    (granularity, description) => {
      setup({ changes: { granularity } });

      expect(screen.getByText("Went quiet")).toBeInTheDocument();
      expect(screen.getByText(description)).toBeInTheDocument();
    },
  );

  it("checks the groups the chart shows", () => {
    setup({ changes: { "lifecycle.shown": ["new", "dormant"] } });

    expect(screen.getByRole("checkbox", { name: /^New/ })).toBeChecked();
    expect(
      screen.getByRole("checkbox", { name: /^Returning/ }),
    ).not.toBeChecked();
    expect(
      screen.getByRole("checkbox", { name: /^Came back/ }),
    ).not.toBeChecked();
    expect(screen.getByRole("checkbox", { name: /^Went quiet/ })).toBeChecked();
  });

  it("adds a checked group in the groups' own order", async () => {
    const { onChange } = setup({
      changes: { "lifecycle.shown": ["new", "dormant"] },
    });

    await userEvent.click(screen.getByRole("checkbox", { name: /^Returning/ }));

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({
      "lifecycle.shown": ["new", "returning", "dormant"],
    });
  });

  it("can uncheck the last group", async () => {
    const { onChange } = setup({ changes: { "lifecycle.shown": ["new"] } });

    await userEvent.click(screen.getByRole("checkbox", { name: /^New/ }));

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({ "lifecycle.shown": [] });
  });
});
