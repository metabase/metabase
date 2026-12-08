import type { QueryBuilderUIControls } from "metabase/redux/store";
import type { StackProps } from "metabase/ui";
import type { ComputedVisualizationSettings, Widget } from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";

import type { UseChartSettingsStateReturned } from "../hooks";
import type { CommonChartSettingsProps } from "../types";

export type BaseChartSettingsProps = {
  initial?: QueryBuilderUIControls["initialChartSetting"];
  computedSettings?: ComputedVisualizationSettings;
  question?: Question;
  widgets: Widget[];
  /** Called after the widget popover closes or shows another widget. */
  onCloseWidget?: () => void;
} & CommonChartSettingsProps &
  Pick<UseChartSettingsStateReturned, "chartSettings" | "transformedSeries"> &
  StackProps;
