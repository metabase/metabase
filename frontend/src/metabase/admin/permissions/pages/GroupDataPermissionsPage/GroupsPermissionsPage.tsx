import { Fragment, useCallback } from "react";
import { useAsync } from "react-use";
import { t } from "ttag";

import { PermissionsEditorLegacyNoSelfServiceWarning } from "metabase/admin/permissions/components/PermissionsEditor/PermissionsEditorLegacyWarning";
import { useListDatabasesQuery } from "metabase/api";
import { getPermissionsBasePath } from "metabase/common/components/PermissionsBasePath/base-path";
import type { ITreeNodeItem } from "metabase/common/components/tree/types";
import {
  type PermissionAction,
  type PermissionEditorBreadcrumb,
  type PermissionEditorEntity,
  type PermissionSectionConfig,
  PermissionsSidebar,
  type RawGroupRouteParams,
  getDatabasesPermissionEditor,
  getGroupFocusPermissionsUrl,
  getGroupsBasePath,
  getGroupsSidebar,
  getHasLoadedGroupDataPermissions,
  getIsLoadingDatabaseTables,
  getLoadingDatabaseTablesError,
  loadDataPermissionsForGroup,
  parseGroupRouteParams,
  updateDataPermission,
} from "metabase/permissions";
import { PLUGIN_ADVANCED_PERMISSIONS, PLUGIN_AUDIT } from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import { Outlet, useNavigate, useParams } from "metabase/router";
import { getSetting } from "metabase/settings";
import type { DataPermissionValue } from "metabase-types/api";

import {
  PermissionsEditor,
  PermissionsEditorEmptyState,
} from "../../components/PermissionsEditor";
import { PermissionsEditorSplitPermsMessage } from "../../components/PermissionsEditor/PermissionsEditorSplitPermsMessage";
import { PermissionsEditorSkeleton } from "../../components/PermissionsEditorSkeleton";
export function GroupsPermissionsPage() {
  const dispatch = useDispatch();
  const navigate = useNavigate();

  // These selectors resolve the focused group from the route, so they take the
  // route params rather than reading them from the store.
  const params = useParams<RawGroupRouteParams>();
  const selectorProps = { params };
  const sidebar = useSelector((state) =>
    getGroupsSidebar(state, selectorProps),
  );
  const isEditorLoading = useSelector((state) =>
    getIsLoadingDatabaseTables(state, selectorProps),
  );
  const editorError = useSelector((state) =>
    getLoadingDatabaseTablesError(state, selectorProps),
  );

  const groupRouteParams = parseGroupRouteParams(params);

  const navigateToItem = (item: ITreeNodeItem) =>
    navigate(`${getGroupsBasePath()}/${item.id}`);

  const { loading: isLoading } = useAsync(async () => {
    if (groupRouteParams.groupId) {
      await dispatch(loadDataPermissionsForGroup(groupRouteParams.groupId));
    }
  }, [groupRouteParams.groupId]);
  const hasLoadedGroupPermissions = useSelector((state) =>
    getHasLoadedGroupDataPermissions(state, groupRouteParams.groupId),
  );

  const permissionEditor = useSelector((state) =>
    getDatabasesPermissionEditor(state, { params }),
  );
  // Already loaded by the data permissions page, so the skeleton can draw a
  // row for each of them
  const { data: databases } = useListDatabasesQuery();
  const showSplitPermsMessage = useSelector((state) =>
    getSetting(state, "show-updated-permission-banner"),
  );

  const handleEntityChange = useCallback(
    (entityType: string) => {
      navigate(`${getPermissionsBasePath()}/data/${entityType}/`);
    },
    [navigate],
  );

  const handleTableItemSelect = useCallback(
    (item: PermissionEditorEntity) => {
      if (groupRouteParams.groupId == null) {
        return;
      }
      navigate(
        getGroupFocusPermissionsUrl(groupRouteParams.groupId, item.entityId),
      );
    },
    [groupRouteParams.groupId, navigate],
  );

  const handlePermissionChange = useCallback(
    (
      item: PermissionEditorEntity,
      permission: PermissionSectionConfig,
      value: DataPermissionValue,
    ) => {
      if (item.entityId == null || groupRouteParams.groupId == null) {
        return;
      }
      dispatch(
        updateDataPermission({
          groupId: groupRouteParams.groupId,
          permission,
          value,
          entityId: item.entityId,
          view: "group",
        }),
      );
    },
    [dispatch, groupRouteParams.groupId],
  );

  const handleAction = (
    action: PermissionAction,
    item: PermissionEditorEntity,
  ) => {
    if (groupRouteParams.groupId == null) {
      return;
    }
    action.onSelect(item.entityId, groupRouteParams.groupId, "group");
  };

  const handleBreadcrumbsItemSelect = (item: PermissionEditorBreadcrumb) => {
    if (item.url) {
      navigate(item.url);
    }
  };

  const showLegacyNoSelfServiceWarning =
    PLUGIN_ADVANCED_PERMISSIONS.shouldShowViewDataColumn &&
    !!permissionEditor?.hasLegacyNoSelfServiceValueInPermissionGraph;

  // The group's permissions are refetched on every visit, but only the first
  // load has nothing to show. While its tables load, the editor of a database
  // has no permissions to show either.
  const isEditorPending =
    (groupRouteParams.groupId != null &&
      isLoading &&
      !hasLoadedGroupPermissions) ||
    isEditorLoading;
  const groupName = sidebar.entityGroups
    .flat()
    .find((item) => item.id === groupRouteParams.groupId)?.name;
  const skeletonRowNames =
    groupRouteParams.databaseId == null
      ? databases?.data
          .filter((db) => !db.router_database_id && !PLUGIN_AUDIT.isAuditDb(db))
          .map((db) => db.name)
      : undefined;

  return (
    <Fragment>
      <PermissionsSidebar
        {...sidebar}
        onSelect={navigateToItem}
        onEntityChange={handleEntityChange}
      />

      {isEditorPending && (
        <PermissionsEditorSkeleton
          title={t`Permissions for the `}
          subject={groupName}
          hasMemberCount
          entityColumnName={
            groupRouteParams.databaseId == null
              ? t`Database name`
              : t`Schema name`
          }
          rowNames={skeletonRowNames}
          areRowsLinks
          preHeaderContent={
            showSplitPermsMessage && <PermissionsEditorSplitPermsMessage />
          }
        />
      )}

      {!permissionEditor && !isEditorPending && (
        <PermissionsEditorEmptyState
          icon="group"
          message={t`Select a group to see its data permissions`}
        />
      )}

      {permissionEditor && !isEditorPending && (
        <PermissionsEditor
          {...permissionEditor}
          error={editorError}
          onSelect={handleTableItemSelect}
          onChange={handlePermissionChange}
          onAction={handleAction}
          onBreadcrumbsItemSelect={handleBreadcrumbsItemSelect}
          preHeaderContent={
            showSplitPermsMessage && <PermissionsEditorSplitPermsMessage />
          }
          postHeaderContent={
            showLegacyNoSelfServiceWarning && (
              <PermissionsEditorLegacyNoSelfServiceWarning />
            )
          }
        />
      )}

      <Outlet />
    </Fragment>
  );
}
