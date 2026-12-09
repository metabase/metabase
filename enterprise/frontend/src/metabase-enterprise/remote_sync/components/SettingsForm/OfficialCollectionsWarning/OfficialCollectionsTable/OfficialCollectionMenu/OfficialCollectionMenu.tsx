import { t } from "ttag";

import { useUpdateCollectionMutation } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import { REGULAR_COLLECTION } from "metabase/common/collections/constants";
import { ForwardRefLink } from "metabase/common/components/Link";
import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { useMetadataToasts } from "metabase/common/hooks";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { Icon, Loader, Menu, PORTAL_CONTAINER_ID, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";

import type { OfficialCollectionsTableRow } from "../types";

type OfficialCollectionMenuProps = {
  readonly row: OfficialCollectionsTableRow;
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
  readonly row: OfficialCollectionsTableRow;
};

function RemoveOfficialBadgeMenuItem({
  row,
}: RemoveOfficialBadgeMenuItemProps) {
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const [updateCollection, { isLoading }] = useUpdateCollectionMutation();
  const { sendErrorToast } = useMetadataToasts();

  const handleClick = async () => {
    const { error } = await updateCollection({
      id: row.id,
      authority_level: REGULAR_COLLECTION.type,
    });
    if (error) {
      sendErrorToast(getErrorMessage(error));
    }
  };

  return (
    <Tooltip
      label={t`Official badges can't be removed while synced content is read-only here`}
      disabled={!isRemoteSyncReadOnly}
      position="right"
      portalProps={{ target: `#${PORTAL_CONTAINER_ID}` }}
    >
      <Menu.Item
        leftSection={<Icon name="close" />}
        rightSection={isLoading ? <Loader size="xs" /> : undefined}
        closeMenuOnClick={false}
        disabled={isRemoteSyncReadOnly || isLoading}
        onClick={handleClick}
      >
        {t`Remove Official badge`}
      </Menu.Item>
    </Tooltip>
  );
}
