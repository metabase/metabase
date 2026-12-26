import { useDisclosure } from "@mantine/hooks";
import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import { CollectionRowMenu } from "metabase/common/collections/components/CollectionRowMenu";
import {
  CollectionRowModal,
  type CollectionRowModalState,
} from "metabase/common/collections/components/CollectionRowModal";
import { EntityEmptyState } from "metabase/common/components/EntityEmptyState";
import { ForwardRefLink } from "metabase/common/components/Link";
import type { OmniPickerTableItem } from "metabase/common/components/Pickers";
import {
  canAccessModelActionsMigration,
  canConvertModelActions,
} from "metabase/common/data-studio/selectors";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { getUserIsAdmin } from "metabase/current-user";
import { LibraryTreePage } from "metabase/data-studio/common/components/LibraryTreePage";
import { useErrorHandling } from "metabase/data-studio/common/hooks/use-error-handling";
import type { TreeItem } from "metabase/data-studio/common/types";
import {
  filterTreeByName,
  isCollectionData,
  openNewCollectionModal,
} from "metabase/data-studio/common/utils";
import { useDispatch, useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import { Button, FixedSizeIcon, Icon, Menu } from "metabase/ui";
import * as Urls from "metabase/urls";

import { ImplicitActionTablePickerModal } from "../../components/ImplicitActionTablePickerModal";
import {
  ACTION_COLLECTION_NAMESPACES,
  ACTION_COLLECTION_PICKER_OPTIONS,
} from "../../constants";
import { useActionDatabases } from "../../hooks/use-action-databases";
import { useBuildActionTree } from "../../hooks/use-build-action-tree";
import { canCreateActions } from "../../utils";

export function ActionListPage() {
  const [searchQuery, setSearchQuery] = useState("");
  const [collectionModal, setCollectionModal] =
    useState<CollectionRowModalState>();
  const {
    databases,
    isLoading: isLoadingDatabases,
    error: databasesError,
  } = useActionDatabases();
  const isAdmin = useSelector(getUserIsAdmin);
  const canAccessMigration = useSelector(canAccessModelActionsMigration);
  const canConvert = useSelector(canConvertModelActions);
  const canCreate = isAdmin && canCreateActions(databases);
  const {
    tree,
    rootCollection,
    isLoading: isLoadingActions,
    error: actionsError,
  } = useBuildActionTree();
  useErrorHandling(actionsError ?? databasesError);

  const isSearchActive = searchQuery.trim().length > 0;
  const visibleTree = useMemo(
    () => (isSearchActive ? filterTreeByName(tree, searchQuery) : tree),
    [isSearchActive, tree, searchQuery],
  );
  const renderRowMenu = useCallback(
    (item: TreeItem) => (
      <ActionRowMenu item={item} onOpenModal={setCollectionModal} />
    ),
    [],
  );

  return (
    <LibraryTreePage
      title={t`Data actions`}
      tree={visibleTree}
      isLoading={isLoadingActions || isLoadingDatabases}
      isSearchActive={isSearchActive}
      searchQuery={searchQuery}
      emptyMessage={t`No actions yet`}
      listEmptyState={
        !isSearchActive &&
        tree.length === 0 && (
          <ActionsEmptyState isAdmin={isAdmin} canCreate={canCreate} />
        )
      }
      createMenu={canCreate && <ActionsCreateMenu />}
      pageMenu={{
        label: t`Data action options`,
        actions: [
          {
            label: t`View archived actions`,
            icon: "view_archive",
            to: Urls.dataStudioArchivedActions(),
          },
          ...(canAccessMigration
            ? [
                {
                  label: t`Migrate model actions`,
                  icon: "model" as const,
                  to: Urls.dataStudioMigrateModelActions(),
                  disabled: !canConvert,
                },
              ]
            : []),
        ],
        permissionsCollection: rootCollection,
        onOpenModal: setCollectionModal,
      }}
      renderRowMenu={renderRowMenu}
      onSearchQueryChange={setSearchQuery}
    >
      <CollectionRowModal
        modal={collectionModal}
        onClose={() => setCollectionModal(undefined)}
      />
    </LibraryTreePage>
  );
}

type ActionsEmptyStateProps = {
  isAdmin: boolean;
  canCreate: boolean;
};

/** Says what data actions are and, when the user cannot create one, what stands in the way. */
function ActionsEmptyState({ isAdmin, canCreate }: ActionsEmptyStateProps) {
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const title = t`No actions yet`;

  if (isRemoteSyncReadOnly) {
    return (
      <EntityEmptyState
        icon="bolt"
        title={title}
        description={t`Queries that change data`}
      />
    );
  }
  if (!isAdmin) {
    return (
      <EntityEmptyState
        icon="bolt"
        title={title}
        description={t`Actions are queries that change data. Only admins can create them.`}
      />
    );
  }
  if (!canCreate) {
    return (
      <EntityEmptyState
        icon="bolt"
        title={title}
        description={t`Actions are queries that change data. To create one, first turn on data actions for a database in its settings.`}
        actionLabel={t`Go to databases`}
        actionUrl={Urls.viewDatabases()}
      />
    );
  }
  return (
    <EntityEmptyState
      icon="bolt"
      title={title}
      description={t`Queries that change data`}
      actionLabel={t`New action`}
      actionUrl={Urls.newDataStudioAction()}
    />
  );
}

type ActionRowMenuProps = {
  item: TreeItem;
  onOpenModal: (modal: CollectionRowModalState) => void;
};

function ActionRowMenu({ item: { data }, onOpenModal }: ActionRowMenuProps) {
  if (!isCollectionData(data)) {
    return null;
  }
  return <CollectionRowMenu collection={data} onOpenModal={onOpenModal} />;
}

function ActionsCreateMenu() {
  const dispatch = useDispatch();
  const navigate = useNavigate();
  const [isPickerOpened, { open: openPicker, close: closePicker }] =
    useDisclosure();

  const handleNewCollectionClick = useCallback(() => {
    dispatch(
      openNewCollectionModal({
        initialCollectionId: null,
        namespaces: ACTION_COLLECTION_NAMESPACES,
        pickerOptions: ACTION_COLLECTION_PICKER_OPTIONS,
      }),
    );
  }, [dispatch]);

  const handleTableChange = useCallback(
    (table: OmniPickerTableItem) => {
      closePicker();
      navigate(Urls.newDataStudioImplicitAction(table.id));
    },
    [closePicker, navigate],
  );

  return (
    <>
      <Menu position="bottom-end">
        <Menu.Target>
          <Button leftSection={<Icon name="add" />}>{t`New`}</Button>
        </Menu.Target>
        <Menu.Dropdown>
          <Menu.Label>{t`Create your action with…`}</Menu.Label>
          <Menu.Item
            leftSection={<FixedSizeIcon name="table2" />}
            onClick={openPicker}
          >
            {t`Table`}
          </Menu.Item>
          <Menu.Item
            component={ForwardRefLink}
            to={Urls.newDataStudioAction()}
            leftSection={<FixedSizeIcon name="sql" />}
          >
            {t`SQL query`}
          </Menu.Item>
          <Menu.Divider />
          <Menu.Item
            leftSection={<FixedSizeIcon name="folder" />}
            onClick={handleNewCollectionClick}
          >
            {t`Collection`}
          </Menu.Item>
        </Menu.Dropdown>
      </Menu>
      {isPickerOpened && (
        <ImplicitActionTablePickerModal
          onChange={handleTableChange}
          onClose={closePicker}
        />
      )}
    </>
  );
}
