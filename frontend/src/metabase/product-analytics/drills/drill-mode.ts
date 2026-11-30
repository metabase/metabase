import { t } from "ttag";

import type {
  ClickAction,
  ClickActionsMode,
} from "metabase/visualizations/types";
import type * as Lib from "metabase-lib";

import { getClickedDrill } from "./drill";

type DrillModeOptions = {
  isDrillValid: (drill: Lib.AnalysisDrill) => boolean;
  onDrill: (drill: Lib.AnalysisDrill) => void;
};

export const getDrillMode = ({
  isDrillValid,
  onDrill,
}: DrillModeOptions): ClickActionsMode => ({
  actionsForClick: (clicked): ClickAction[] => {
    const drill = getClickedDrill(clicked);
    if (drill === null || !isDrillValid(drill)) {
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
