import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { ProductAnalysisGranularity, RowValue } from "metabase-types/api";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import type { DrillValue } from "../drills/drill";
import { createNewAnalysis } from "../new-analysis";
import { EVENTS_PROVIDER, getCohortsInfo, getTableQuery } from "../test-utils";

import { COHORTS_CONFIG } from "./cohorts";

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);

const INFO = getCohortsInfo(
  createNewAnalysis("cohorts", ORDERS_ID, EVENTS_PROVIDER),
);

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
    expect(COHORTS_CONFIG.getVizSettings(INFO)).toEqual({
      "cohort.tooltip_columns": ["avg_events"],
      column_settings: {
        [getColumnKey({ name: "avg_events" })]: {
          column_title: "Events per returning person",
        },
      },
    });
  });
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
          { ...INFO, granularity },
          { breakoutQuery: TABLE_QUERY, eventQuery: TABLE_QUERY },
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
      COHORTS_CONFIG.describeDrill(INFO, getDrillValues("January 4, 2026", 2)),
    ).toBe("Started January 4, 2026 and came back in week 2");
  });

  it("says so when the people came back in that period or later", () => {
    expect(
      COHORTS_CONFIG.describeDrill(
        { ...INFO, "cohorts.return_rule": "or-later" },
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
          { ...INFO, granularity },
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
      COHORTS_CONFIG.describeDrill(INFO, getDrillValues(cohort, offset)),
    ).toBeNull();
  });
});
