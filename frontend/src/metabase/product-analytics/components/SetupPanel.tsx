import type { ReactNode } from "react";
import { t } from "ttag";

import { Box } from "metabase/ui";

import { SidePanel } from "./SidePanel";

const MAX_WIDTH = 640;

type SetupPanelProps = {
  children: ReactNode;
  onClose: () => void;
};

/** The widgets that set up the analysis, under a heading. Its width can be dragged. */
export const SetupPanel = ({ children, onClose }: SetupPanelProps) => (
  <SidePanel
    title={t`Setup`}
    resizeEdge="right"
    maxWidth={MAX_WIDTH}
    onClose={onClose}
  >
    <Box flex={1} mih={0} px="xl" pt="xl" style={{ overflowY: "auto" }}>
      {children}
    </Box>
  </SidePanel>
);
