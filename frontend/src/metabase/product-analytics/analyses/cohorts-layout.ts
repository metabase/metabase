import { match } from "ts-pattern";
import { t } from "ttag";

import type { CohortsAnalysisDisplayInfo } from "metabase-lib/analysis";
import type { ProductAnalysisGranularity } from "metabase-types/api";

/** How a Cohorts analysis is laid out, once the settings that don't apply are set aside. */
export type CohortsLayout = {
  isCurves: boolean;
  isPercent: boolean;
  canPickLines: boolean;
  isAverage: boolean;
  canPickXAxis: boolean;
  isByDate: boolean;
};

// The planner picks its query by the same rules: `cohorts-average?` and
// `cohorts-by-date?` in `metabase.lib.analysis`. Keep them alike.
export const getCohortsLayout = (
  info: CohortsAnalysisDisplayInfo,
): CohortsLayout => {
  const isCurves = info["cohorts.view"] === "curves";
  const canPickLines = isCurves && info.breakout === null;
  const isAverage = canPickLines && info["cohorts.lines"] === "average";
  const canPickXAxis =
    canPickLines && !isAverage && info["cohorts.return_rule"] === "exactly";
  return {
    isCurves,
    isPercent: info["cohorts.values"] === "percent",
    canPickLines,
    isAverage,
    canPickXAxis,
    isByDate: canPickXAxis && info["cohorts.x_axis"] === "date",
  };
};

export const getOffsetTitle = (granularity: ProductAnalysisGranularity) =>
  match(granularity)
    .with("day", () => t`Days since start`)
    .with("week", () => t`Weeks since start`)
    .with("month", () => t`Months since start`)
    .exhaustive();
