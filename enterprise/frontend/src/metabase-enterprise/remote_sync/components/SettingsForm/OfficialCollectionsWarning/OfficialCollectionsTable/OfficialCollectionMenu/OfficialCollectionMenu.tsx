import { t } from "ttag";

import { useUpdateCollectionMutation } from "metabase/api";
import { REGULAR_COLLECTION } from "metabase/common/collections/constants";
import { ForwardRefLink } from "metabase/common/components/Link";
import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { useMetadataToasts } from "metabase/common/hooks";
import { useSetting } from "metabase/settings";
import { Icon, Menu, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";

import type { OfficialCollectionsTableRow } from "../types";

type OfficialCollectionMenuProps = {
  row: OfficialCollectionsTableRow;
};

export function OfficialCollectionMenu({ row }: OfficialCollectionMenuProps) {
  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <MoreMenuButton aria-label={t`${row.name} options`} />
      </Menu.Target>
      <Menu.Dropdown>
        <Menu.Item
          component={ForwardRefLink}
          to={Urls.collection(row)}
          target="_blank"
          leftSection={<Icon name="external" />}
        >
          {t`Open`}
        </Menu.Item>
        {row.isOfficial && <RemoveOfficialBadgeMenuItem row={row} />}
      </Menu.Dropdown>
    </Menu>
  );
}

type RemoveOfficialBadgeMenuItemProps = {
  row: OfficialCollectionsTableRow;
};

function RemoveOfficialBadgeMenuItem({
  row,
}: RemoveOfficialBadgeMenuItemProps) {
  const isRemoteSyncEnabled = useSetting("remote-sync-enabled");
  const remoteSyncType = useSetting("remote-sync-type");
  const isRemoteSyncReadOnly =
    Boolean(isRemoteSyncEnabled) && remoteSyncType === "read-only";
  const [updateCollection] = useUpdateCollectionMutation();
  const { sendErrorToast } = useMetadataToasts();

  const handleClick = async () => {
    const { error } = await updateCollection({
      id: row.id,
      authority_level: REGULAR_COLLECTION.type,
    });
    if (error) {
      sendErrorToast(t`Failed to remove the Official badge from ${row.name}`);
    }
  };

  return (
    <Tooltip
      label={t`Official badges can't be removed while publishing from Git`}
      disabled={!isRemoteSyncReadOnly}
      position="right"
    >
      <Menu.Item
        leftSection={<Icon name="close" />}
        disabled={isRemoteSyncReadOnly}
        onClick={handleClick}
      >
        {t`Remove Official badge`}
      </Menu.Item>
    </Tooltip>
  );
}
