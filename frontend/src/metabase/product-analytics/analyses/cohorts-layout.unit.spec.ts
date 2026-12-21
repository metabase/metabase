import type { CohortsAnalysisDisplayInfo } from "metabase-lib/analysis";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { createNewAnalysis } from "../new-analysis";
import {
  EVENTS_PROVIDER,
  getBreakoutClause,
  getCohortsInfo,
  getTableQuery,
} from "../test-utils";

import { type CohortsLayout, getCohortsLayout } from "./cohorts-layout";

const INFO = getCohortsInfo(
  createNewAnalysis("cohorts", ORDERS_ID, EVENTS_PROVIDER),
);

const BY_CATEGORY = getBreakoutClause(
  getTableQuery(SAMPLE_PROVIDER, ORDERS_ID),
  "Product → Category",
);

/** Curves with every setting that only some curves have. */
const CURVES: CohortsAnalysisDisplayInfo = {
  ...INFO,
  "cohorts.view": "curves",
  "cohorts.lines": "average",
  "cohorts.x_axis": "date",
};

describe("getCohortsLayout", () => {
  it.each<[string, Partial<CohortsAnalysisDisplayInfo>, CohortsLayout]>([
    [
      "the table has no lines or x-axis to pick",
      { "cohorts.view": "table" },
      {
        isCurves: false,
        isPercent: true,
        canPickLines: false,
        isAverage: false,
        canPickXAxis: false,
        isByDate: false,
      },
    ],
    [
      "the average has no x-axis to pick",
      {},
      {
        isCurves: true,
        isPercent: true,
        canPickLines: true,
        isAverage: true,
        canPickXAxis: false,
        isByDate: false,
      },
    ],
    [
      "each cohort's curve can run along the dates",
      { "cohorts.lines": "each" },
      {
        isCurves: true,
        isPercent: true,
        canPickLines: true,
        isAverage: false,
        canPickXAxis: true,
        isByDate: true,
      },
    ],
    [
      'the "or later" rule has no dates',
      { "cohorts.lines": "each", "cohorts.return_rule": "or-later" },
      {
        isCurves: true,
        isPercent: true,
        canPickLines: true,
        isAverage: false,
        canPickXAxis: false,
        isByDate: false,
      },
    ],
    [
      "a breakout has a line per group, so no lines or x-axis to pick",
      { breakout: BY_CATEGORY },
      {
        isCurves: true,
        isPercent: true,
        canPickLines: false,
        isAverage: false,
        canPickXAxis: false,
        isByDate: false,
      },
    ],
    [
      "counts in place of percentages",
      { "cohorts.lines": "each", "cohorts.values": "count" },
      {
        isCurves: true,
        isPercent: false,
        canPickLines: true,
        isAverage: false,
        canPickXAxis: true,
        isByDate: true,
      },
    ],
  ])("%s", (_name, changes, layout) => {
    expect(getCohortsLayout({ ...CURVES, ...changes })).toEqual(layout);
  });

  it("keeps each cohort's curve along the periods since its start by default", () => {
    expect(
      getCohortsLayout({ ...INFO, "cohorts.view": "curves" }),
    ).toMatchObject({ canPickXAxis: true, isAverage: false, isByDate: false });
  });
});
