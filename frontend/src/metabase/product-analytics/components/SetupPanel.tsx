import { t } from "ttag";

import { Box } from "metabase/ui";
import ChartSettingsWidget from "metabase/visualizations/components/ChartSettingsWidget";

import type { AnalysisSettingWidget } from "../analyses/config";

import { SidePanel } from "./SidePanel";

// ChartSettingsWidget insets itself for the chart settings sidebar; the panel
// pads its content already.
const WIDGET_STYLE = { marginInline: 0 };

const MAX_WIDTH = 640;

type SetupPanelProps = {
  widgets: AnalysisSettingWidget[];
  onClose: () => void;
};

/** The analysis's settings, as widgets under a heading. Its width can be dragged. */
export const SetupPanel = ({ widgets, onClose }: SetupPanelProps) => (
  <SidePanel
    title={t`Setup`}
    resizeEdge="right"
    maxWidth={MAX_WIDTH}
    onClose={onClose}
  >
    <Box flex={1} mih={0} px="xl" pt="xl" style={{ overflowY: "auto" }}>
      {widgets.map((widget) => (
        <ChartSettingsWidget key={widget.id} {...widget} style={WIDGET_STYLE} />
      ))}
    </Box>
  </SidePanel>
);
