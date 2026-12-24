import { useDidUpdate } from "@mantine/hooks";
import { type ReactNode, useState } from "react";
import { t } from "ttag";

import {
  PLUGIN_STORAGE_SETUP,
  useStorageSetup,
} from "metabase/common/components/upsells/StoragePurchaseModal";
import CS from "metabase/css/core/index.css";
import { PLUGIN_UPLOAD_MANAGEMENT } from "metabase/plugins";
import { useSetting } from "metabase/settings";
import { Box, Flex, Icon, Modal, Tabs } from "metabase/ui";

import type { AddDataTab } from "../../types";

import S from "./AddDataModal.module.css";
import { AddDataModalHeader } from "./AddDataModalHeader";
import { CSVPanel } from "./CSVPanel";
import { DatabasesPanel } from "./DatabasesPanel";
import { trackAddDataTabClicked } from "./analytics";

const DEFAULT_TAB: AddDataTab = "db";

type AddDataModalProps = {
  initialTab?: AddDataTab;
  /** Path of the setup guide that opened this, so the flow can return there. */
  returnToSetupGuide?: string;
  opened: boolean;
  onClose: () => void;
};

export function AddDataModal({
  initialTab,
  returnToSetupGuide,
  opened,
  onClose,
}: AddDataModalProps) {
  return (
    // Outside `Modal.Root` so setup state and its polling survive the modal
    // closing, and so the purchase modal it hosts replaces this one rather than
    // stacking. `enabled` defers the add-ons fetch until the modal is shown.
    <PLUGIN_STORAGE_SETUP.StorageSetupProvider enabled={opened}>
      <AddDataModalContent
        initialTab={initialTab}
        returnToSetupGuide={returnToSetupGuide}
        opened={opened}
        onClose={onClose}
      />
    </PLUGIN_STORAGE_SETUP.StorageSetupProvider>
  );
}

type AddDataModalContentProps = {
  initialTab?: AddDataTab;
  returnToSetupGuide?: string;
  opened: boolean;
  onClose: () => void;
};

function AddDataModalContent({
  initialTab,
  returnToSetupGuide,
  opened,
  onClose,
}: AddDataModalContentProps) {
  const { isPurchaseModalOpened } = useStorageSetup();
  const [activeTab, setActiveTab] = useState<AddDataTab>(
    initialTab ?? DEFAULT_TAB,
  );

  useDidUpdate(() => setActiveTab(initialTab ?? DEFAULT_TAB), [initialTab]);

  const handleTabChange = (tab: AddDataTab | null) => {
    if (tab === null || tab === activeTab) {
      return;
    }
    trackAddDataTabClicked(tab);
    setActiveTab(tab);
  };

  return (
    // Hides itself, but stays mounted, while the purchase confirmation is up,
    // so the confirmation replaces it instead of stacking on top of it.
    <Modal.Root
      opened={opened && !isPurchaseModalOpened}
      onClose={onClose}
      size="auto"
    >
      <Modal.Overlay />
      <Modal.Content h="30rem">
        <Tabs
          value={activeTab}
          onChange={handleTabChange}
          variant="none"
          orientation="vertical"
          classNames={{
            list: S.list,
            tab: S.tab,
            tabLabel: S.tabLabel,
          }}
          h="100%"
        >
          <AddDataNav />
          <Flex component="main" direction="column" w="30rem">
            <AddDataModalHeader activeTab={activeTab} onClose={onClose} />
            <AddDataTabPanel value="db">
              <DatabasesPanel returnToSetupGuide={returnToSetupGuide} />
            </AddDataTabPanel>
            <AddDataTabPanel value="csv">
              <CSVPanel onClose={onClose} />
            </AddDataTabPanel>
            <AddDataTabPanel value="gsheets">
              <PLUGIN_UPLOAD_MANAGEMENT.GdriveAddDataPanel onClose={onClose} />
            </AddDataTabPanel>
          </Flex>
        </Tabs>
      </Modal.Content>
    </Modal.Root>
  );
}

function AddDataNav() {
  const isHosted = useSetting("is-hosted?");

  return (
    <Box component="nav" w="14rem" className={CS.borderRight}>
      <Flex component="header" align="center" h="5rem" px="1.5rem">
        <Modal.Title fz="lg">{t`Add data`}</Modal.Title>
      </Flex>
      {/* Both CSV and Google Sheets stay visible even when the panel can only say
      "contact an admin" — the tabs advertise what Metabase can do. Google Sheets
      is conditional only on the instance being hosted. */}
      <Tabs.List px="lg" pb="xl">
        <Tabs.Tab value="db" leftSection={<Icon name="database" />}>
          {t`Database`}
        </Tabs.Tab>
        <Tabs.Tab value="csv" leftSection={<Icon name="table2" />}>
          {t`CSV`}
        </Tabs.Tab>
        {isHosted && (
          <Tabs.Tab value="gsheets" leftSection={<Icon name="document" />}>
            {t`Google Sheets`}
          </Tabs.Tab>
        )}
      </Tabs.List>
    </Box>
  );
}

type AddDataTabPanelProps = {
  value: AddDataTab;
  children: ReactNode;
};

function AddDataTabPanel({ value, children }: AddDataTabPanelProps) {
  return (
    <Tabs.Panel
      value={value}
      flex={1}
      px="xl"
      pb="xl"
      style={{ overflow: "hidden" }}
    >
      {children}
    </Tabs.Panel>
  );
}
