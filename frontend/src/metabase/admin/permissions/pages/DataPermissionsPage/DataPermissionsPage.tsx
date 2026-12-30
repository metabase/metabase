import { useAsync } from "react-use";

import {
  skipToken,
  useGetDatabaseMetadataQuery,
  useListDatabasesQuery,
  useListPermissionsGroupsQuery,
} from "metabase/api";
import { isAdminGroup, isDefaultGroup } from "metabase/common/utils/groups";
import {
  DATABASE_TABLES_QUERY,
  DataPermissionsHelp,
  getDiff,
  getHasLoadedGroupDataPermissions,
  getIsDataPermissionsDirty,
  loadDataPermissionsForGroup,
  restoreLoadedPermissions,
  saveDataPermissions,
} from "metabase/permissions";
import { useDispatch, useSelector } from "metabase/redux";
import { Outlet, useParams } from "metabase/router";
import type { GroupInfo } from "metabase-types/api";

import { DataPermissionsPageSkeleton } from "../../components/DataPermissionsPageSkeleton";
import { PermissionsPageLayout } from "../../components/PermissionsPageLayout/PermissionsPageLayout";

const EMPTY_GROUP_LIST: GroupInfo[] = [];

export function DataPermissionsPage() {
  const params = useParams<{ databaseId: string }>();
  const { isLoading: isLoadingDatabases } = useListDatabasesQuery();
  const { data, isLoading: isLoadingGroups } = useListPermissionsGroupsQuery(
    {},
  );
  const groups = data ?? EMPTY_GROUP_LIST;
  const isDirty = useSelector(getIsDataPermissionsDirty);
  const diff = useSelector((state) => getDiff(state, { groups }));
  const dispatch = useDispatch();

  const resetPermissions = () => dispatch(restoreLoadedPermissions());
  const savePermissions = () => dispatch(saveDataPermissions());

  const allUsers = groups.find(isDefaultGroup);
  const admins = groups.find(isAdminGroup);

  const { loading: isLoadingAllUsers } = useAsync(async () => {
    if (isLoadingGroups) {
      return;
    }
    await dispatch(loadDataPermissionsForGroup(allUsers?.id));
  }, [isLoadingGroups]);

  const { loading: isLoadingAdminstrators } = useAsync(async () => {
    if (isLoadingGroups) {
      return;
    }
    await dispatch(loadDataPermissionsForGroup(admins?.id));
  }, [isLoadingGroups]);

  const { isLoading: isLoadingTables } = useGetDatabaseMetadataQuery(
    params.databaseId !== undefined
      ? { id: Number(params.databaseId), ...DATABASE_TABLES_QUERY }
      : skipToken,
  );

  // The page refetches these on every visit, but has what it needs to show
  // once they've loaded the first time
  const hasLoadedPermissions = useSelector(
    (state) =>
      getHasLoadedGroupDataPermissions(state, allUsers?.id) &&
      getHasLoadedGroupDataPermissions(state, admins?.id),
  );
  const isLoadingPermissions =
    (isLoadingAllUsers || isLoadingAdminstrators) && !hasLoadedPermissions;
  const isLoading =
    isLoadingDatabases ||
    isLoadingGroups ||
    isLoadingPermissions ||
    isLoadingTables;

  return (
    <PermissionsPageLayout
      tab="data"
      onLoad={resetPermissions}
      onSave={savePermissions}
      diff={diff}
      isDirty={isDirty}
      helpContent={<DataPermissionsHelp />}
      canShowSplitPermsModal={!isLoading}
    >
      {isLoading ? <DataPermissionsPageSkeleton /> : <Outlet />}
    </PermissionsPageLayout>
  );
}
