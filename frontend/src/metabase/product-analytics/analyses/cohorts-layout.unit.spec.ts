import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import type { CohortsAnalysisDisplayInfo } from "metabase-lib/analysis";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  COHORTS_EVENTS_PROVIDER,
  createCohortsAnalysis,
  getBreakoutClause,
  getCohortsInfo,
} from "../test-utils";

import { type CohortsLayout, getCohortsLayout } from "./cohorts-layout";

const ANALYSIS = createCohortsAnalysis(ORDERS_ID, COHORTS_EVENTS_PROVIDER);

const INFO = getCohortsInfo(ANALYSIS);

const BY_CATEGORY = getBreakoutClause(
  LibAnalysis.breakoutQuery(ANALYSIS),
  "Product → Category",
);

const AVERAGE_BY_DATE: CohortsAnalysisDisplayInfo = {
  ...INFO,
  "cohorts.view": "curves",
  "cohorts.lines": "average",
  "cohorts.x_axis": "date",
};

const getColumnNames = (query: Lib.Query) =>
  Lib.returnedColumns(query, -1).map(
    (column) => Lib.displayInfo(query, -1, column).name,
  );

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
        isStackedArea: false,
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
        isStackedArea: false,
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
        isStackedArea: false,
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
        isStackedArea: false,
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
        isStackedArea: false,
      },
    ],
    [
      "counts by date are a stacked area",
      { "cohorts.lines": "each", "cohorts.values": "count" },
      {
        isCurves: true,
        isPercent: false,
        canPickLines: true,
        isAverage: false,
        canPickXAxis: true,
        isByDate: true,
        isStackedArea: true,
      },
    ],
    [
      "counts since the start are lines",
      {
        "cohorts.lines": "each",
        "cohorts.x_axis": "since-start",
        "cohorts.values": "count",
      },
      {
        isCurves: true,
        isPercent: false,
        canPickLines: true,
        isAverage: false,
        canPickXAxis: true,
        isByDate: false,
        isStackedArea: false,
      },
    ],
  ])("%s", (_name, changes, layout) => {
    expect(getCohortsLayout({ ...AVERAGE_BY_DATE, ...changes })).toEqual(
      layout,
    );
  });

  describe("against the planner, which picks the query by the same rules", () => {
    const CASES = (["table", "curves"] as const).flatMap((view) =>
      (["each", "average"] as const).flatMap((lines) =>
        (["since-start", "date"] as const).flatMap((xAxis) =>
          (["exactly", "or-later"] as const).flatMap((returnRule) =>
            [null, BY_CATEGORY].map((breakout) => ({
              name: [view, lines, xAxis, returnRule, breakout && "breakout"]
                .filter(Boolean)
                .join(", "),
              changes: {
                "cohorts.view": view,
                "cohorts.lines": lines,
                "cohorts.x_axis": xAxis,
                "cohorts.return_rule": returnRule,
                breakout,
              },
            })),
          ),
        ),
      ),
    );

    it.each(CASES)(
      "has the average and the dates when the query does: $name",
      ({ changes }) => {
        const analysis = LibAnalysis.updateAnalysis(ANALYSIS, changes);
        const columnNames = getColumnNames(LibAnalysis.buildQuery(analysis));

        expect(getCohortsLayout(getCohortsInfo(analysis))).toMatchObject({
          isAverage: !columnNames.includes("cohort"),
          isByDate: columnNames.includes("date"),
        });
      },
    );
  });
});
