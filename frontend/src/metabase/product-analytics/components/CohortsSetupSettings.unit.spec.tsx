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

import { createNewAnalysis } from "../new-analysis";
import { EVENTS_PROVIDER, getCohortsInfo } from "../test-utils";

import { CohortsSetupSettings } from "./CohortsSetupSettings";

type SetupOpts = {
  granularity?: ProductAnalysisGranularity;
};

const setup = ({ granularity = "week" }: SetupOpts = {}) => {
  const analysis = LibAnalysis.updateAnalysis(
    createNewAnalysis("cohorts", ORDERS_ID, EVENTS_PROVIDER),
    { granularity },
  );
  const onChange = jest.fn<void, [LibAnalysis.AnalysisChanges<"cohorts">]>();
  renderWithProviders(
    <CohortsSetupSettings
      info={getCohortsInfo(analysis)}
      eventQuery={LibAnalysis.eventQuery(analysis)}
      eventNames={null}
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
});
