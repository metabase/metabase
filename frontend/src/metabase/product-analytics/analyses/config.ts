import type { ProductAnalyticsKind } from "metabase-types/api";

import { COHORTS_CONFIG } from "./cohorts";
import { HABIT_CONFIG } from "./habit";
import type { AnalysisConfig } from "./types";

const ANALYSIS_CONFIGS: {
  [K in ProductAnalyticsKind]: AnalysisConfig<K>;
} = {
  habit: HABIT_CONFIG,
  cohorts: COHORTS_CONFIG,
};

export const getAnalysisConfig = <K extends ProductAnalyticsKind>(
  kind: K,
): AnalysisConfig<K> => ANALYSIS_CONFIGS[kind];
