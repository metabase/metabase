import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { Box, Flex, Group, Modal } from "metabase/ui";
import * as Urls from "metabase/urls";

import type { AddDataTab } from "../../../types";
import { useAddDataState } from "../hooks";

type AddDataModalHeaderProps = {
  activeTab: AddDataTab;
  onClose: () => void;
};

export function AddDataModalHeader({
  activeTab,
  onClose,
}: AddDataModalHeaderProps) {
  const { areUploadsEnabled, canManageUploads, isAdmin, hasAttachedDwh } =
    useAddDataState();

  return (
    <Flex
      component="header"
      align="center"
      h="5rem"
      px="1.5rem"
      style={{ flexShrink: 0 }}
    >
      <Group ml="auto" align="center" justify="flex-end" gap="xl">
        {activeTab === "db" && isAdmin && (
          <HeaderLink to={Urls.viewDatabases()} text={t`Manage databases`} />
        )}
        {activeTab === "csv" && canManageUploads && areUploadsEnabled && (
          <HeaderLink to={Urls.uploadsSettings()} text={t`Manage uploads`} />
        )}
        {activeTab === "gsheets" && isAdmin && hasAttachedDwh && (
          <HeaderLink to={Urls.uploadsSettings()} text={t`Manage imports`} />
        )}
        <Modal.CloseButton size="1rem" onClick={onClose} />
      </Group>
    </Flex>
  );
}

type HeaderLinkProps = {
  to: string;
  text: string;
};

function HeaderLink({ to, text }: HeaderLinkProps) {
  return (
    <Box component={Link} to={to} fw="bold" c="core-brand">
      {text}
    </Box>
  );
}
