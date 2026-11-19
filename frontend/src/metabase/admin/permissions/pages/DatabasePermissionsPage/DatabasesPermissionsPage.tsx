import { Fragment, useCallback } from "react";
import { useAsync } from "react-use";
import { t } from "ttag";

import { PermissionsEditorLegacyNoSelfServiceWarning } from "metabase/admin/permissions/components/PermissionsEditor/PermissionsEditorLegacyWarning";
import { getPermissionsBasePath } from "metabase/common/components/PermissionsBasePath/base-path";
import type { ITreeNodeItem } from "metabase/common/components/tree/types";
import {
  type DataTreeNodeItem,
  type PermissionAction,
  type PermissionEditorBreadcrumb,
  type PermissionEditorEntity,
  type PermissionSectionConfig,
  PermissionsSidebar,
  type RawDataRouteParams,
  assertNumericId,
  getDataFocusSidebar,
  getDatabaseFocusPermissionsUrl,
  getDatabasesBasePath,
  getGroupsDataPermissionEditor,
  getIsLoadingDatabaseTables,
  getLoadingDatabaseTablesError,
  loadDataPermissionsForDb,
  parseDataRouteParams,
  updateDataPermission,
} from "metabase/permissions";
import {
  PLUGIN_ADVANCED_PERMISSIONS,
  PLUGIN_FAILED_SANDBOXES,
} from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import { Outlet, useNavigate, useParams } from "metabase/router";
import { getSetting } from "metabase/settings";
import { Center, Loader } from "metabase/ui";
import type { DataPermissionValue } from "metabase-types/api";

import {
  PermissionsEditor,
  PermissionsEditorEmptyState,
} from "../../components/PermissionsEditor";
import { PermissionsEditorSplitPermsMessage } from "../../components/PermissionsEditor/PermissionsEditorSplitPermsMessage";

const isDataTreeNodeItem = (item: ITreeNodeItem): item is DataTreeNodeItem =>
  "entityId" in item;

export function DatabasesPermissionsPage() {
  const dispatch = useDispatch();
  const navigate = useNavigate();

  // These selectors resolve the focused database/schema/table from the route,
  // so they take the route params rather than reading them from the store.
  const params = useParams<RawDataRouteParams>();
  const selectorProps = { params };
  const sidebar = useSelector((state) =>
    getDataFocusSidebar(state, selectorProps),
  );
  const isSidebarLoading = useSelector((state) =>
    getIsLoadingDatabaseTables(state, selectorProps),
  );
  const sidebarError = useSelector((state) =>
    getLoadingDatabaseTablesError(state, selectorProps),
  );

  const dataRouteParams = parseDataRouteParams(params);
  const permissionEditor = useSelector((state) =>
    getGroupsDataPermissionEditor(state, { params: dataRouteParams }),
  );

  const navigateToItem = (item: ITreeNodeItem) =>
    navigate(
      getDatabaseFocusPermissionsUrl(
        // The sidebar types `onSelect` with the base tree item, but every node
        // it renders here comes from `getDataFocusSidebar`, which builds
        // `DataTreeNodeItem`s carrying an `entityId`.
        (item as DataTreeNodeItem).entityId,
      ),
    );
  const navigateToDatabaseList = () => navigate(getDatabasesBasePath());

  const showSplitPermsMessage = useSelector((state) =>
    getSetting(state, "show-updated-permission-banner"),
  );

  const { loading: isLoading } = useAsync(async () => {
    if (dataRouteParams.databaseId) {
      await dispatch(loadDataPermissionsForDb(dataRouteParams.databaseId));
    }
  }, [dataRouteParams.databaseId]);

  const handleEntityChange = useCallback(
    (entityType: string) => {
      navigate(`${getPermissionsBasePath()}/data/${entityType}`);
    },
    [navigate],
  );

  const handlePermissionChange = useCallback(
    (
      item: PermissionEditorEntity,
      permission: PermissionSectionConfig,
      value: DataPermissionValue,
    ) => {
      if (!item.entityId) {
        return;
      }
      dispatch(
        updateDataPermission({
          groupId: assertNumericId(item.id),
          permission,
          value,
          entityId: item.entityId,
          view: "database",
        }),
      );
    },
    [dispatch],
  );

  const handleAction = (
    action: PermissionAction,
    item: PermissionEditorEntity,
  ) => {
    action.onSelect(item.entityId, assertNumericId(item.id), "database");
  };

  const renderDataMark = useCallback(
    (item: ITreeNodeItem) =>
      isDataTreeNodeItem(item) ? (
        <PLUGIN_FAILED_SANDBOXES.SidebarMark entityId={item.entityId} />
      ) : null,
    [],
  );

  const renderCellMark = useCallback(
    (item: PermissionEditorEntity, permission: PermissionSectionConfig) =>
      item.entityId != null && typeof item.id === "number" ? (
        <PLUGIN_FAILED_SANDBOXES.CellMark
          groupId={item.id}
          entityId={item.entityId}
          permission={permission.permission}
          value={permission.value}
          view="database"
        />
      ) : null,
    [],
  );

  const handleBreadcrumbsItemSelect = (item: PermissionEditorBreadcrumb) => {
    if (item.url) {
      navigate(item.url);
    }
  };

  const showLegacyNoSelfServiceWarning =
    PLUGIN_ADVANCED_PERMISSIONS.shouldShowViewDataColumn &&
    !!permissionEditor?.hasLegacyNoSelfServiceValueInPermissionGraph;

  return (
    <Fragment>
      <PermissionsSidebar
        {...(sidebar ?? { entityGroups: [], filterPlaceholder: "" })}
        error={sidebarError}
        isLoading={isSidebarLoading}
        onSelect={navigateToItem}
        onBack={params.databaseId == null ? undefined : navigateToDatabaseList}
        onEntityChange={handleEntityChange}
        itemRightSection={renderDataMark}
      />
      {isLoading && (
        <Center style={{ flexGrow: 1 }}>
          <Loader size="lg" />
        </Center>
      )}
      {!permissionEditor && !isLoading && (
        <PermissionsEditorEmptyState
          icon="database"
          message={t`Select a database to see group permissions`}
        />
      )}

      {permissionEditor && !isLoading && (
        <PermissionsEditor
          {...permissionEditor}
          onBreadcrumbsItemSelect={handleBreadcrumbsItemSelect}
          onChange={handlePermissionChange}
          onAction={handleAction}
          cellRightSection={renderCellMark}
          preHeaderContent={() => (
            <>
              {showSplitPermsMessage && <PermissionsEditorSplitPermsMessage />}
            </>
          )}
          postHeaderContent={() => (
            <>
              {showLegacyNoSelfServiceWarning && (
                <PermissionsEditorLegacyNoSelfServiceWarning />
              )}
            </>
          )}
        />
      )}

      <Outlet />
    </Fragment>
  );
}
