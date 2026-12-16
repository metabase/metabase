import { type JSX, type ReactNode, useState } from "react";
import { t } from "ttag";

import {
  OFFICIAL_COLLECTION,
  REGULAR_COLLECTION,
} from "metabase/common/collections/constants";
import {
  canMoveCollection,
  isDataAppCollection,
  isDedicatedTenantCollectionRoot,
  isOfficialCollection,
  isPersonalCollection,
  isRootCollection,
} from "metabase/common/collections/utils";
import { ForwardRefLink } from "metabase/common/components/Link";
import { useHasDashboardQuestionCandidates } from "metabase/common/components/MoveQuestionsIntoDashboardsModal/hooks";
import { UserHasSeenAll } from "metabase/common/components/UserHasSeen/UserHasSeenAll";
import {
  PLUGIN_COLLECTION_CLEANUP,
  PLUGIN_OFFICIAL_COLLECTIONS,
  PLUGIN_TENANTS,
} from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getIsSyncedContentOfficial } from "metabase/settings";
import { ActionIcon, Icon, Indicator, Menu, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Collection } from "metabase-types/api";

export interface CollectionMenuProps {
  collection: Collection;
  isAdmin: boolean;
  onUpdateCollection: (entity: Collection, values: Partial<Collection>) => void;
}

const mergeArrays = (arr: ReactNode[][]): ReactNode[] => {
  const filteredArr = arr.filter((v) => v.length > 0);
  return filteredArr.length === 0
    ? []
    : filteredArr.reduce((acc, val, index) =>
        acc.concat(<Menu.Divider key={`divider-${index}`} />, ...val),
      );
};

export const CollectionMenu = ({
  collection,
  isAdmin,
  onUpdateCollection,
}: CollectionMenuProps): JSX.Element | null => {
  const [menuOpen, setMenuOpen] = useState(false);

  const hasDqCandidates = useHasDashboardQuestionCandidates(collection.id);
  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);

  const url = Urls.collection(collection);
  const isRoot = isRootCollection(collection);
  const isPersonal = isPersonalCollection(collection);
  const isSharedTenantCollection =
    PLUGIN_TENANTS.isTenantCollection(collection);

  const canWrite = collection.can_write;
  const canMove = canMoveCollection(collection);
  const canToggleOfficial =
    isAdmin &&
    !isRoot &&
    canWrite &&
    PLUGIN_OFFICIAL_COLLECTIONS.isEnabled &&
    !isSyncedContentOfficial &&
    !isSharedTenantCollection;

  const moveItems = [];
  const cleanupItems = [];
  const editItems = [];
  const trashItems = [];

  if (canMove) {
    moveItems.push(
      <Menu.Item
        key="collection-move"
        leftSection={<Icon name="move" />}
        component={ForwardRefLink}
        to={`${url}/move`}
      >{t`Move`}</Menu.Item>,
    );
  }

  if (canToggleOfficial) {
    if (isOfficialCollection(collection, { isSyncedContentOfficial })) {
      editItems.push(
        <Menu.Item
          key="collection-remove-official"
          leftSection={<Icon name="close" />}
          onClick={() =>
            onUpdateCollection(collection, {
              authority_level: REGULAR_COLLECTION.type,
            })
          }
        >{t`Remove Official badge`}</Menu.Item>,
      );
    } else {
      editItems.push(
        <Menu.Item
          key="collection-make-official"
          leftSection={<Icon name={OFFICIAL_COLLECTION.icon} />}
          onClick={() =>
            onUpdateCollection(collection, {
              authority_level: OFFICIAL_COLLECTION.type,
            })
          }
        >{t`Make collection official`}</Menu.Item>,
      );
    }
  }

  if (
    isAdmin &&
    !isPersonal &&
    !isDedicatedTenantCollectionRoot(collection) &&
    !isSharedTenantCollection &&
    // a data app's collection takes its permissions from the groups assigned to the app
    !isDataAppCollection(collection)
  ) {
    editItems.push(
      <Menu.Item
        key="collection-edit"
        leftSection={<Icon name="lock" />}
        component={ForwardRefLink}
        to={`${url}/permissions`}
      >{t`Edit permissions`}</Menu.Item>,
    );
  }

  const { menuItems: cleanupMenuItems } =
    PLUGIN_COLLECTION_CLEANUP.useGetCleanUpMenuItems(collection);

  cleanupItems.push(...cleanupMenuItems);

  if (hasDqCandidates) {
    cleanupItems.push(
      <Menu.Item
        key="collection-move-questions"
        leftSection={<Icon name="add_to_dash" />}
        component={ForwardRefLink}
        to={`${url}/move-questions-dashboard`}
      >{t`Move questions into their dashboards`}</Menu.Item>,
    );
  }

  if (canMove) {
    trashItems.push(
      <Menu.Item
        key="collection-trash"
        leftSection={<Icon name="trash" />}
        component={ForwardRefLink}
        to={`${url}/archive`}
      >{t`Move to trash`}</Menu.Item>,
    );
  }

  const items = mergeArrays([moveItems, editItems, cleanupItems, trashItems]);

  if (items.length === 0) {
    return null;
  }

  return (
    <UserHasSeenAll id="collection-menu">
      {({ hasSeenAll, handleUpdate }) => (
        <Menu
          position="bottom-end"
          opened={menuOpen}
          onChange={setMenuOpen}
          keepMounted
          onOpen={handleUpdate}
        >
          <Menu.Target>
            <Tooltip
              label={t`Move, trash, and more...`}
              position="bottom"
              disabled={menuOpen}
            >
              <Indicator
                disabled={hasSeenAll}
                size={6}
                offset={6}
                data-testid="menu-indicator-root"
              >
                <ActionIcon variant="subtle">
                  <Icon name="ellipsis" c="text-primary" />
                </ActionIcon>
              </Indicator>
            </Tooltip>
          </Menu.Target>

          <Menu.Dropdown>{items}</Menu.Dropdown>
        </Menu>
      )}
    </UserHasSeenAll>
  );
};
