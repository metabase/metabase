import { Mode } from "metabase/querying/click-actions/Mode";
import { getQueryMode } from "metabase/querying/click-actions/lib/modes";
import { DefaultMode } from "metabase/querying/click-actions/modes/DefaultMode";
import { ProductAnalysisMode } from "metabase/querying/click-actions/modes/ProductAnalysisMode";
import type { QueryClickActionsMode } from "metabase/querying/click-actions/types";
import type { ClickActionsMode } from "metabase/visualizations/types";
import type Question from "metabase-lib/v1/Question";

import { DashboardClickAction } from "./DashboardClickAction";

const DashboardDefaultMode: QueryClickActionsMode = {
  ...DefaultMode,
  clickActions: [...DefaultMode.clickActions, DashboardClickAction],
};

const DashboardProductAnalysisMode: QueryClickActionsMode = {
  ...ProductAnalysisMode,
  clickActions: [...ProductAnalysisMode.clickActions, DashboardClickAction],
};

function getDashboardQueryMode(question: Question): QueryClickActionsMode {
  const mode = getQueryMode(question);
  if (mode === DefaultMode) {
    return DashboardDefaultMode;
  }
  if (mode === ProductAnalysisMode) {
    return DashboardProductAnalysisMode;
  }
  return mode;
}

export const dashboardClickActionMode: ClickActionsMode = new Mode(
  getDashboardQueryMode,
);
