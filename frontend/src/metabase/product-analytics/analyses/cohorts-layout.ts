import type { CohortsAnalysisDisplayInfo } from "metabase-lib/analysis";

export type CohortsLayout = {
  isCurves: boolean;
  isPercent: boolean;
  canPickLines: boolean;
  isAverage: boolean;
  canPickXAxis: boolean;
  isByDate: boolean;
  isStackedArea: boolean;
};

// The planner picks its query by the same rules: `cohorts-average?` and
// `cohorts-by-date?` in `metabase.lib.analysis`. Keep them alike.
export const getCohortsLayout = (
  info: CohortsAnalysisDisplayInfo,
): CohortsLayout => {
  const isCurves = info["cohorts.view"] === "curves";
  const isPercent = info["cohorts.values"] === "percent";
  const canPickLines = isCurves && info.breakout === null;
  const isAverage = canPickLines && info["cohorts.lines"] === "average";
  const canPickXAxis =
    canPickLines && !isAverage && info["cohorts.return_rule"] === "exactly";
  const isByDate = canPickXAxis && info["cohorts.x_axis"] === "date";
  return {
    isCurves,
    isPercent,
    canPickLines,
    isAverage,
    canPickXAxis,
    isByDate,
    // Counts by date add up to the people who came back in each period.
    isStackedArea: isByDate && !isPercent,
  };
};
