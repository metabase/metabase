import { createContext, useContext } from "react";

import type { CardId } from "metabase-types/api";

type StatsRequiredFilterContextValue = {
  isEnforced: boolean;
  editedQuestionId?: CardId;
};

const DEFAULT_STATS_REQUIRED_FILTER: StatsRequiredFilterContextValue = {
  isEnforced: false,
};

export const StatsRequiredFilterContext =
  createContext<StatsRequiredFilterContextValue>(DEFAULT_STATS_REQUIRED_FILTER);

export const useStatsRequiredFilter = () =>
  useContext(StatsRequiredFilterContext);
