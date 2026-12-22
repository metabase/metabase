import type { ProductAnalyticsKind } from "metabase-types/api";

import { COHORTS_CONFIG } from "./cohorts";
import { HABIT_CONFIG } from "./habit";
import { LIFECYCLE_CONFIG } from "./lifecycle";
import type { AnalysisConfig } from "./types";

const ANALYSIS_CONFIGS: {
  [K in ProductAnalyticsKind]: AnalysisConfig<K>;
} = {
  habit: HABIT_CONFIG,
  lifecycle: LIFECYCLE_CONFIG,
  cohorts: COHORTS_CONFIG,
};

export const getAnalysisConfig = <K extends ProductAnalyticsKind>(
  kind: K,
): AnalysisConfig<K> => ANALYSIS_CONFIGS[kind];
