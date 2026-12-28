import { t } from "ttag";

import type {
  ClickAction,
  ClickActionsMode,
} from "metabase/visualizations/types";
import type * as Lib from "metabase-lib";
import type * as LibAnalysis from "metabase-lib/analysis";

import { getClickedDrill } from "./drill";

type DrillModeOptions = {
  query: Lib.Query;
  onDrill: (drill: LibAnalysis.AnalysisDrill) => void;
};

export const getDrillMode = ({
  query,
  onDrill,
}: DrillModeOptions): ClickActionsMode => ({
  actionsForClick: (clicked): ClickAction[] => {
    const drill = getClickedDrill(query, clicked);
    if (drill === null) {
      return [];
    }
    return [
      {
        name: "product-analytics.see-actors",
        type: "custom",
        section: "custom",
        buttonType: "horizontal",
        icon: "list",
        title: t`See these people`,
        onClick: ({ closePopover }) => {
          closePopover();
          onDrill(drill);
        },
      },
    ];
  },
});
