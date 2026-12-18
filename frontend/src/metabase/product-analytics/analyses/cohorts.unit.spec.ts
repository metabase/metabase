import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { ProductAnalysisGranularity, RowValue } from "metabase-types/api";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { getTableQuery } from "../base-query";
import type { DrillValue } from "../drills/drill";
import { ORDERS_EVENT_TABLE, getColumnUniqueKey } from "../test-utils";

import { COHORTS_CONFIG } from "./cohorts";
import { DATE_RANGE_SECTION } from "./common-settings";
import { getAnalysisSettingWidgets } from "./config";
import type { CohortsSettings } from "./types";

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

const getDrillValues = (
  cohort: string | undefined,
  offset: RowValue | undefined,
): Map<string, DrillValue> =>
  new Map(
    [
      cohort !== undefined
        ? ["cohort", { value: "2026-01-04T00:00:00Z", displayValue: cohort }]
        : undefined,
      offset !== undefined
        ? ["offset", { value: offset, displayValue: String(offset) }]
        : undefined,
    ].filter((entry): entry is [string, DrillValue] => entry !== undefined),
  );

describe("COHORTS_CONFIG", () => {
  it("adds the events per returning person to a cell's tooltip", () => {
    expect(COHORTS_CONFIG.getVizSettings(SETTINGS)).toEqual({
      "cohort.tooltip_columns": ["avg_events"],
      column_settings: {
        [getColumnKey({ name: "avg_events" })]: {
          column_title: "Events per returning person",
        },
      },
    });
  });
});

describe("COHORTS_CONFIG return rule", () => {
  const getReturnRuleOptions = (granularity: ProductAnalysisGranularity) => {
    const settings = { ...SETTINGS, granularity };
    const widget = getAnalysisSettingWidgets(
      "cohorts",
      CONTEXT,
      settings,
      settings,
      jest.fn(),
    ).find((widget) => widget.id === "cohorts.return_rule");
    return widget?.props?.data;
  };

  it.each<[ProductAnalysisGranularity, string]>([
    ["day", "day"],
    ["week", "week"],
    ["month", "month"],
  ])("names its options by the granularity: %s", (granularity, unit) => {
    expect(getReturnRuleOptions(granularity)).toEqual([
      { label: `In that ${unit}`, value: "exactly" },
      { label: `In that ${unit} or later`, value: "or-later" },
    ]);
  });
});

describe("COHORTS_CONFIG periods after the last event", () => {
  const getWidget = (dateRange: string) => {
    const settings = { ...SETTINGS, date_range: dateRange };
    return getAnalysisSettingWidgets(
      "cohorts",
      CONTEXT,
      settings,
      settings,
      jest.fn(),
    ).find((widget) => widget.id === "cohorts.show_empty_periods");
  };

  it("is a switch for the date range's popover that says when to turn it on", () => {
    expect(getWidget("past90days")).toMatchObject({
      section: DATE_RANGE_SECTION,
      value: false,
      hidden: false,
      props: {
        label: "Show periods after the last event",
        description:
          "The table ends at the last period that has any event. Turn this on if the data really stops there, for example when a filter leaves out everyone after some date. The zeros after it are then real.",
      },
    });
  });

  it.each([
    ["a relative range", "past90days"],
    ["a relative range with the current period", "past3months~"],
    ["a range between two dates", "2022-03-01~2022-12-31"],
    ["one day", "2022-03-01"],
  ])("is shown for %s", (_name, dateRange) => {
    expect(getWidget(dateRange)).toMatchObject({ hidden: false });
  });

  it.each([
    ["a range with no end", "2022-03-01~"],
    ["a range with no start", "~2022-12-31"],
    ["a range that leaves out some days", "exclude-days-Sat-Sun"],
  ])(
    "is hidden for %s, where the table always ends at the last event",
    (_name, dateRange) => {
      expect(getWidget(dateRange)).toMatchObject({ hidden: true });
    },
  );
});

describe("COHORTS_CONFIG.getDrillVizSettings", () => {
  it.each<[ProductAnalysisGranularity, string]>([
    ["day", "Days since start"],
    ["week", "Weeks since start"],
    ["month", "Months since start"],
  ])(
    "titles the planner's columns by the granularity: %s",
    (granularity, title) => {
      expect(
        COHORTS_CONFIG.getDrillVizSettings(
          { ...SETTINGS, granularity },
          TABLE_QUERY,
        ),
      ).toEqual({
        column_settings: {
          [getColumnKey({ name: "USER_ID" })]: { column_title: "User ID" },
          [getColumnKey({ name: "cohort" })]: {
            column_title: "Cohort",
            time_enabled: null,
          },
          [getColumnKey({ name: "offset" })]: { column_title: title },
          [getColumnKey({ name: "events" })]: { column_title: "Return events" },
        },
      });
    },
  );
});

describe("COHORTS_CONFIG.describeDrill", () => {
  it("names the cohort and the period the people came back in", () => {
    expect(
      COHORTS_CONFIG.describeDrill(
        SETTINGS,
        getDrillValues("January 4, 2026", 2),
      ),
    ).toBe("Started January 4, 2026 and came back in week 2");
  });

  it("says so when the people came back in that period or later", () => {
    expect(
      COHORTS_CONFIG.describeDrill(
        { ...SETTINGS, "cohorts.return_rule": "or-later" },
        getDrillValues("January 4, 2026", 2),
      ),
    ).toBe("Started January 4, 2026 and came back in week 2 or later");
  });

  it.each<[ProductAnalysisGranularity, string, string]>([
    [
      "day",
      "January 4, 2026",
      "Started January 4, 2026 and came back on day 3",
    ],
    ["month", "January 2026", "Started January 2026 and came back in month 3"],
  ])(
    "names the period by the granularity: %s",
    (granularity, cohort, title) => {
      expect(
        COHORTS_CONFIG.describeDrill(
          { ...SETTINGS, granularity },
          getDrillValues(cohort, 3),
        ),
      ).toBe(title);
    },
  );

  it.each<[string, string | undefined, RowValue | undefined]>([
    ["no cohort", undefined, 2],
    ["no offset", "January 4, 2026", undefined],
    ["an offset that isn't a number", "January 4, 2026", "2"],
  ])("can't say for a drill with %s", (_case, cohort, offset) => {
    expect(
      COHORTS_CONFIG.describeDrill(SETTINGS, getDrillValues(cohort, offset)),
    ).toBeNull();
  });
});
