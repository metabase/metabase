import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { DATE_RANGE_SECTION } from "../../analyses/common-settings";
import { getAnalysisSettingWidgets } from "../../analyses/config";
import type { CohortsSettings } from "../../analyses/types";
import { getTableQuery } from "../../base-query";
import { ORDERS_EVENT_TABLE, getColumnUniqueKey } from "../../test-utils";

import { DateRangeButton } from "./DateRangeButton";

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);

const CONTEXT = {
  table: ORDERS_EVENT_TABLE,
  metadataProvider: SAMPLE_PROVIDER,
};

const SETTINGS: CohortsSettings = {
  base_query: Lib.toJsQuery(TABLE_QUERY),
  "columns.person": getColumnUniqueKey(TABLE_QUERY, "USER_ID"),
  "columns.timestamp": getColumnUniqueKey(TABLE_QUERY, "CREATED_AT"),
  date_range: "past90days",
  counting: "person",
  granularity: "week",
  drill: null,
  "display.settings": {},
  "display.colors": {},
  "cohorts.start": null,
  "cohorts.return": null,
  "cohorts.return_rule": "exactly",
  "cohorts.show_empty_periods": false,
  breakout: null,
};

const getCohortsWidgets = (
  changes: Partial<CohortsSettings>,
  onChange: (changes: Partial<CohortsSettings>) => void,
) =>
  getAnalysisSettingWidgets(
    "cohorts",
    CONTEXT,
    SETTINGS,
    { ...SETTINGS, ...changes },
    onChange,
  ).filter((widget) => widget.section === DATE_RANGE_SECTION);

interface SetupOpts {
  value?: string;
  hasWidgets?: boolean;
}

const setup = async ({
  value = SETTINGS.date_range,
  hasWidgets = false,
}: SetupOpts = {}) => {
  const onChange = jest.fn<void, [Partial<CohortsSettings>]>();

  renderWithProviders(
    <DateRangeButton
      value={value}
      getWidgets={hasWidgets ? getCohortsWidgets : undefined}
      onChange={onChange}
    />,
  );
  await userEvent.click(screen.getByRole("button"));

  return { onChange };
};

const setInterval = async (interval: string) => {
  const input = await screen.findByLabelText("Interval");
  await userEvent.clear(input);
  await userEvent.type(input, interval);
};

const apply = () =>
  userEvent.click(screen.getByRole("button", { name: "Apply" }));

describe("DateRangeButton", () => {
  it("applies a changed date range", async () => {
    const { onChange } = await setup();

    await setInterval("30");
    await apply();

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({ date_range: "past30days" });
  });

  it("applies nothing when nothing changed", async () => {
    const { onChange } = await setup();

    await screen.findByLabelText("Interval");
    await apply();

    expect(onChange).not.toHaveBeenCalled();
  });

  it("applies a change to one of its settings with the date range, not before", async () => {
    const { onChange } = await setup({ hasWidgets: true });

    await userEvent.click(
      await screen.findByRole("switch", {
        name: "Show periods after the last event",
      }),
    );
    await setInterval("30");

    expect(onChange).not.toHaveBeenCalled();

    await apply();

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({
      date_range: "past30days",
      "cohorts.show_empty_periods": true,
    });
  });

  it("applies a change to one of its settings alone", async () => {
    const { onChange } = await setup({ hasWidgets: true });

    await userEvent.click(
      await screen.findByRole("switch", {
        name: "Show periods after the last event",
      }),
    );
    await apply();

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({
      "cohorts.show_empty_periods": true,
    });
  });

  describe("on a view of the picker with no Apply button", () => {
    const toggleSetting = async () =>
      userEvent.click(
        await screen.findByRole("switch", {
          name: "Show periods after the last event",
        }),
      );

    it("offers its settings with an Apply button of its own", async () => {
      const { onChange } = await setup({
        value: "thismonth",
        hasWidgets: true,
      });

      await toggleSetting();

      expect(onChange).not.toHaveBeenCalled();

      await apply();

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenCalledWith({
        "cohorts.show_empty_periods": true,
      });
    });

    it("applies a change to one of its settings with a range picked there", async () => {
      const { onChange } = await setup({
        value: "thismonth",
        hasWidgets: true,
      });

      await toggleSetting();
      await userEvent.click(screen.getByText("Year"));

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenCalledWith({
        date_range: "thisyear",
        "cohorts.show_empty_periods": true,
      });
    });

    it("adds no Apply button without settings", async () => {
      await setup({ value: "thismonth" });

      expect(
        await screen.findByRole("radiogroup", { name: "Current" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Apply" }),
      ).not.toBeInTheDocument();
    });
  });
});
