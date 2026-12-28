import type { ComponentType, ReactNode } from "react";
import { t } from "ttag";

import { Box, Tabs } from "metabase/ui";
import type { ProductAnalyticsKind } from "metabase-types/api";

import type { SetupSettingsProps } from "../analyses/types";

import { SidePanel } from "./SidePanel";

const MAX_WIDTH = 640;

// The tabs wrap the panel, so their list can be its header. Their own element
// has no box, or it would be the workspace's flex item in place of the panel.
const TABS_STYLE = { display: "contents" };

type SetupPanelProps<K extends ProductAnalyticsKind> = SetupSettingsProps<K> & {
  SetupSettings: ComponentType<SetupSettingsProps<K>>;
  AdvancedSettings?: ComponentType<SetupSettingsProps<K>>;
  onClose: () => void;
};

/**
 * The widgets that set up the analysis, with the advanced ones, if its kind
 * has any, on a tab of their own. Its width can be dragged.
 */
export const SetupPanel = <K extends ProductAnalyticsKind>({
  SetupSettings,
  AdvancedSettings,
  info,
  eventQuery,
  onChange,
  onClose,
}: SetupPanelProps<K>) => {
  const setup = (
    <SetupSettings info={info} eventQuery={eventQuery} onChange={onChange} />
  );

  if (AdvancedSettings === undefined) {
    return (
      <SetupSidePanel onClose={onClose}>
        <SetupPanelBody>{setup}</SetupPanelBody>
      </SetupSidePanel>
    );
  }

  return (
    <Tabs defaultValue="setup" style={TABS_STYLE}>
      <SetupSidePanel
        header={
          <Tabs.List flex={1}>
            <Tabs.Tab value="setup">{t`Setup`}</Tabs.Tab>
            <Tabs.Tab value="advanced">{t`Advanced`}</Tabs.Tab>
          </Tabs.List>
        }
        onClose={onClose}
      >
        <SetupPanelBody>
          <Tabs.Panel value="setup">{setup}</Tabs.Panel>
          <Tabs.Panel value="advanced">
            <AdvancedSettings
              info={info}
              eventQuery={eventQuery}
              onChange={onChange}
            />
          </Tabs.Panel>
        </SetupPanelBody>
      </SetupSidePanel>
    </Tabs>
  );
};

type SetupSidePanelProps = {
  header?: ReactNode;
  onClose: () => void;
  children: ReactNode;
};

const SetupSidePanel = ({ header, onClose, children }: SetupSidePanelProps) => (
  <SidePanel
    title={t`Setup`}
    header={header}
    resizeEdge="right"
    maxWidth={MAX_WIDTH}
    onClose={onClose}
  >
    {children}
  </SidePanel>
);

type SetupPanelBodyProps = {
  children: ReactNode;
};

const SetupPanelBody = ({ children }: SetupPanelBodyProps) => (
  <Box flex={1} mih={0} px="xl" pt="xl" style={{ overflowY: "auto" }}>
    {children}
  </Box>
);
