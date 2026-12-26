import { match } from "ts-pattern";
import { t } from "ttag";

import {
  isRootCollection,
  isTransformsCollection,
} from "metabase/common/collections/utils";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { getUserIsAdmin } from "metabase/current-user";
import { PLUGIN_LIBRARY, PLUGIN_SNIPPET_FOLDERS } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  FixedSizeIcon,
  Icon,
  Menu,
  Tooltip,
} from "metabase/ui";
import type { Collection } from "metabase-types/api";

import type { CollectionRowModalState } from "../CollectionRowModal";
import { UnarchiveCollectionButton } from "../UnarchiveCollectionButton";

type CollectionRowMenuProps = {
  collection: Collection;
  onOpenModal: (modal: CollectionRowModalState) => void;
  customArchiveMessage?: string;
  /** Offers a "Delete" item when the caller lets the user delete this collection. */
  onDelete?: (collection: Collection) => void;
};

export function CollectionRowMenu({
  collection,
  onOpenModal,
  customArchiveMessage,
  onDelete,
}: CollectionRowMenuProps) {
  const isAdmin = useSelector(getUserIsAdmin);
  const remoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);

  const hasPermissionsModal = match(collection.namespace)
    .with("data-actions", () => true)
    .with("transforms", () => false)
    .with("snippets", () => PLUGIN_SNIPPET_FOLDERS.isEnabled)
    .otherwise(() => PLUGIN_LIBRARY.isEnabled);
  const showPermissionsOption = isAdmin && hasPermissionsModal;

  const isRoot = isRootCollection(collection);
  const canEdit = collection.can_write && !remoteSyncReadOnly;
  // a transforms folder is deleted, never archived: the API refuses to archive it
  const canArchive = !isTransformsCollection(collection);

  if (collection.archived) {
    return canEdit ? (
      <UnarchiveCollectionButton collection={collection} />
    ) : null;
  }

  const showEditOptions = canEdit && !isRoot;
  if (!showEditOptions && !showPermissionsOption) {
    return null;
  }

  const optionsLabel = match(collection.namespace)
    .with("snippets", () => t`Snippet folder options`)
    .with("data-actions", () => t`Folder options`)
    .otherwise(() => t`Collection options`);
  const isFolder =
    collection.namespace === "snippets" ||
    collection.namespace === "data-actions";

  return (
    <Box onClick={(e) => e.stopPropagation()}>
      <Menu position="bottom-end">
        <Menu.Target>
          <Tooltip
            label={optionsLabel}
            onClick={(e) => e.stopPropagation()}
            openDelay={1000}
          >
            <ActionIcon variant="subtle" aria-label={optionsLabel} size="md">
              <FixedSizeIcon name="ellipsis" size={16} />
            </ActionIcon>
          </Tooltip>
        </Menu.Target>
        <Menu.Dropdown>
          {showEditOptions && (
            <Menu.Item
              leftSection={<Icon name="pencil" />}
              onClick={() => onOpenModal({ type: "edit", collection })}
            >
              {isFolder ? t`Edit folder details` : t`Edit collection details`}
            </Menu.Item>
          )}
          {showPermissionsOption && (
            <Menu.Item
              leftSection={<Icon name="lock" />}
              onClick={() => onOpenModal({ type: "permissions", collection })}
            >
              {t`Change permissions`}
            </Menu.Item>
          )}
          {showEditOptions && onDelete != null && (
            <Menu.Item
              leftSection={<Icon name="trash" />}
              onClick={() => onDelete(collection)}
              c="feedback-negative"
            >
              {t`Delete`}
            </Menu.Item>
          )}
          {showEditOptions && canArchive && (
            <Menu.Item
              leftSection={<Icon name="archive" />}
              onClick={() =>
                onOpenModal({
                  type: "archive",
                  collection,
                  customArchiveMessage,
                })
              }
              c="feedback-negative"
            >
              {t`Archive`}
            </Menu.Item>
          )}
        </Menu.Dropdown>
      </Menu>
    </Box>
  );
}
