import { createSelector } from "@reduxjs/toolkit";
import { t } from "ttag";
import _ from "underscore";

import { collectionApi } from "metabase/api";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import {
  getCollectionIcon,
  isInstanceAnalyticsCollection,
  isLibraryRootOrSubCollection,
  nonPersonalOrArchivedCollection,
} from "metabase/common/collections/utils";
import {
  getGroupNameLocalized,
  getGroupSortOrder,
  getSpecialGroupType,
  isDefaultGroup,
} from "metabase/common/utils/groups";
import { PLUGIN_TENANTS } from "metabase/plugins";
import type {
  CollectionTreeItem,
  ExpandedCollection,
  State,
} from "metabase/redux/store";
import {
  getIsRemoteSyncEnabled,
  getIsRemoteSyncMarkOfficial,
} from "metabase/settings";
import { isNotNull } from "metabase/utils/types";
import {
  type Collection,
  type CollectionId,
  type CollectionNamespace,
  type CollectionPermissions,
  DataPermission,
  DataPermissionType,
  DataPermissionValue,
  type Group as GroupType,
  type SpecialGroupType,
} from "metabase-types/api";

import { COLLECTION_OPTIONS } from "../constants/collections-permissions";
import { Messages } from "../constants/messages";
import type { PermissionEditorType } from "../types";

import { getPermissionWarningModal } from "./confirmations";
import { selectGroupList } from "./data-permissions/groups";

export const collectionsQuery = {
  "exclude-other-user-collections": true,
  "exclude-archived": true,
  "include-library": true,
} as const;

export const getIsCollectionPermissionsDirty = createSelector(
  (state: State) => state.admin.permissions.collectionPermissions,
  (state: State) => state.admin.permissions.originalCollectionPermissions,
  (
    permissions: CollectionPermissions,
    originalPermissions: CollectionPermissions,
  ) => JSON.stringify(permissions) !== JSON.stringify(originalPermissions),
);

export type CollectionIdProps = {
  // Either an extracted `CollectionId` or a raw route param, which is a string.
  params: { collectionId?: CollectionId | string };
  namespace?: CollectionNamespace;
};

export const getCurrentCollectionId = (
  _state: State,
  props: CollectionIdProps,
) => {
  if (props.params.collectionId == null) {
    return undefined;
  }

  return props.params.collectionId === ROOT_COLLECTION.id
    ? ROOT_COLLECTION.id
    : parseInt(String(props.params.collectionId));
};

type CollectionTreeOpts = {
  isRemoteSyncEnabled: boolean;
  isRemoteSyncMarkOfficial: boolean;
};

const getRootCollectionTreeItem = (opts: CollectionTreeOpts) => {
  const rootCollectionIcon = getCollectionIcon(ROOT_COLLECTION, opts);
  return {
    ...ROOT_COLLECTION,
    icon: rootCollectionIcon.name,
    iconColor: rootCollectionIcon.color,
  };
};

const getCollections = (state: State) => {
  const queryState =
    collectionApi.endpoints.listCollectionsTree.select(collectionsQuery)(state);
  return (queryState?.data ?? []).filter(nonPersonalOrArchivedCollection);
};

const getCollectionsTree = createSelector(
  [getCollections, getIsRemoteSyncEnabled, getIsRemoteSyncMarkOfficial],
  (collections, isRemoteSyncEnabled, isRemoteSyncMarkOfficial) => {
    const opts = { isRemoteSyncEnabled, isRemoteSyncMarkOfficial };
    const libraryCollections = collections.filter(isLibraryRootOrSubCollection);
    const nonLibraryCollections = collections.filter(
      (collection: Collection) => !isLibraryRootOrSubCollection(collection),
    );

    return [
      ...buildCollectionTree(libraryCollections, opts),
      getRootCollectionTreeItem(opts),
      ...buildCollectionTree(nonLibraryCollections, opts),
    ];
  },
);

export function buildCollectionTree(
  collections: Collection[] | null,
  opts: CollectionTreeOpts,
): CollectionTreeItem[] {
  if (collections == null) {
    return [];
  }
  return collections.map((collection: Collection) => {
    return {
      id: collection.id,
      name: collection.name,
      icon: getCollectionIcon(collection, opts),
      children: collection?.children
        ? buildCollectionTree(collection.children, opts)
        : [],
    };
  });
}

export type CollectionSidebarType = {
  selectedId?: CollectionId;
  title: string;
  entityGroups: CollectionTreeItem[][];
  filterPlaceholder: string;
};

export const getCollectionsSidebar = createSelector(
  getCollectionsTree,
  getCurrentCollectionId,
  (collectionsTree, collectionId): CollectionSidebarType => {
    return {
      selectedId: collectionId,
      title: t`Collections`,
      entityGroups: [collectionsTree || []],
      filterPlaceholder: t`Search for a collection`,
    };
  },
);

const getCollectionsPermissions = (state: State) =>
  state.admin.permissions.collectionPermissions;

const findCollection = (
  collections: Collection[],
  collectionId: CollectionId,
): Collection | null => {
  if (collections.length === 0) {
    return null;
  }

  const collection = collections.find(
    (collection) => collection.id === collectionId,
  );

  if (collection) {
    return collection;
  }

  return findCollection(
    collections.map((collection) => collection.children ?? []).flat(),
    collectionId,
  );
};

const getCollection = createSelector(
  [getCurrentCollectionId, getCollections],
  (collectionId, collections): Collection | null => {
    if (collectionId == null) {
      return null;
    }

    if (collectionId === ROOT_COLLECTION.id) {
      return {
        ...ROOT_COLLECTION,
        description: null,
        can_write: true,
        can_restore: false,
        can_delete: false,
        namespace: null,
        children: collections,
      };
    }

    return findCollection(collections, collectionId);
  },
);

const FOLDER_NAMESPACES: CollectionNamespace[] = ["snippets", "data-actions"];

const getFolder = (
  state: State,
  props: CollectionIdProps,
  namespace: CollectionNamespace,
) => {
  const folderId = getCurrentCollectionId(state, props);
  const folders = collectionApi.endpoints.listCollections.select({
    namespace,
  })(state).data;

  return folders?.find((folder: Collection) => folder.id === folderId);
};

export const getCollectionEntity = (
  state: State,
  props: CollectionIdProps,
): Collection | undefined => {
  const namespace = props.namespace ?? null;
  return FOLDER_NAMESPACES.includes(namespace)
    ? getFolder(state, props, namespace)
    : (getCollection(state, props) ?? undefined);
};

const getCollectionPermission = (
  permissions: CollectionPermissions,
  groupId: number,
  collectionId: CollectionId,
): DataPermissionValue =>
  // Collection permission levels ("write", "read", "none") are a subset of
  // the values the permission editor models with `DataPermissionValue`.
  (permissions[groupId]?.[collectionId] || "none") as DataPermissionValue;

const getNamespace = (_state: State, props: CollectionIdProps) =>
  props.namespace;

const ADMIN_ONLY_WRITE_NAMESPACE_HINTS: Partial<
  Record<NonNullable<CollectionNamespace>, () => string>
> = {
  "data-actions": () => Messages.ONLY_ADMINS_CAN_CURATE_DATA_ACTIONS,
  "data-apps": () => Messages.ONLY_ADMINS_CAN_CURATE_DATA_APPS,
};

const getAdminOnlyWriteHint = (namespace?: CollectionNamespace) =>
  namespace != null
    ? ADMIN_ONLY_WRITE_NAMESPACE_HINTS[namespace]?.()
    : undefined;

const isAdminOnlyWriteNamespace = (namespace?: CollectionNamespace) =>
  getAdminOnlyWriteHint(namespace) != null;

type CollectionOptionsOpts = {
  value: DataPermissionValue;
  isIACollection: boolean;
  isAdminOnlyWrite: boolean;
  isTenantCollection: boolean;
  isExternal: boolean;
};

const canCurate = ({
  value,
  isIACollection,
  isAdminOnlyWrite,
  isTenantCollection,
  isExternal,
}: CollectionOptionsOpts) =>
  !isIACollection &&
  !(isAdminOnlyWrite && value !== COLLECTION_OPTIONS.write.value) &&
  !(isTenantCollection && isExternal);

const getCollectionOptions = (opts: CollectionOptionsOpts) =>
  canCurate(opts)
    ? [
        COLLECTION_OPTIONS.write,
        COLLECTION_OPTIONS.read,
        COLLECTION_OPTIONS.none,
      ]
    : [COLLECTION_OPTIONS.read, COLLECTION_OPTIONS.none];

const getCollectionAccessColumn = (namespace?: CollectionNamespace) => {
  const hint = getAdminOnlyWriteHint(namespace);
  return { name: t`Collection access`, ...(hint != null && { hint }) };
};

const getToggleLabel = (namespace?: CollectionNamespace) =>
  FOLDER_NAMESPACES.includes(namespace ?? null)
    ? t`Also change sub-folders`
    : t`Also change sub-collections`;

const getCollectionDisabledTooltip = (
  groupType: SpecialGroupType,
  isLibrary: boolean,
  isIACollection: boolean,
): string | null => {
  if (groupType === "admin" && isIACollection) {
    return t`This instance analytics collection is read-only for admin users`;
  }
  if (groupType === "analyst" && isLibrary) {
    return Messages.UNABLE_TO_CHANGE_DATA_ANALYST_LIBRARY_PERMISSIONS;
  }
  switch (groupType) {
    case "admin":
      return Messages.UNABLE_TO_CHANGE_ADMIN_PERMISSIONS;
    case "external":
      return Messages.EXTERNAL_USERS_NO_ACCESS_COLLECTION;
    default:
      return null;
  }
};

export const getCollectionsPermissionEditor = createSelector(
  getCollectionsPermissions,
  getCollectionEntity,
  selectGroupList,
  getNamespace,
  (permissions, collection, groups, namespace): PermissionEditorType | null => {
    if (!permissions || collection == null) {
      return null;
    }

    const hasChildren = (collection.children?.length ?? 0) > 0;
    const toggleLabel = hasChildren ? getToggleLabel(namespace) : null;
    const isAdminOnlyWrite = isAdminOnlyWriteNamespace(namespace);
    const isTenantCollection = PLUGIN_TENANTS.isTenantCollection(collection);
    // Tenant groups may view data actions, which the data apps of tenant users run.
    const isDataActions = namespace === "data-actions";
    const isOpenToTenantGroups = isTenantCollection || isDataActions;

    const sortedGroups = [...groups].sort(
      (a, b) => getGroupSortOrder(a) - getGroupSortOrder(b),
    );

    const entities = sortedGroups
      .map((group: GroupType) => {
        const isExternalUsersGroup = PLUGIN_TENANTS.isExternalUsersGroup(group);
        const isTenantGroup = PLUGIN_TENANTS.isTenantGroup(group);
        const isExternal = isExternalUsersGroup || isTenantGroup;
        const groupType = getSpecialGroupType(
          group,
          isExternal && !isDataActions,
        );
        const isLibrary = isLibraryRootOrSubCollection(collection);
        const defaultGroup = _.find(
          groups,
          isExternalUsersGroup
            ? PLUGIN_TENANTS.isExternalUsersGroup
            : isDefaultGroup,
        );

        if (isTenantGroup && !isOpenToTenantGroups) {
          return null;
        }

        if (!defaultGroup) {
          return null;
        }

        const defaultGroupPermission = getCollectionPermission(
          permissions,
          defaultGroup.id,
          collection.id,
        );

        const confirmations = (newValue: DataPermissionValue) => [
          getPermissionWarningModal(
            newValue,
            defaultGroupPermission,
            null,
            defaultGroup,
            group.id,
          ),
        ];

        const isIACollection = isInstanceAnalyticsCollection(collection);
        const value = getCollectionPermission(
          permissions,
          group.id,
          collection.id,
        );

        const options = getCollectionOptions({
          value,
          isIACollection,
          isAdminOnlyWrite,
          isTenantCollection,
          isExternal,
        });

        const disabledTooltip = getCollectionDisabledTooltip(
          groupType,
          isLibrary,
          isIACollection,
        );

        const isDisabled =
          (!isOpenToTenantGroups && isExternal) || disabledTooltip !== null;

        return {
          id: group.id,
          name: getGroupNameLocalized(group),
          icon: isTenantGroup ? (
            <PLUGIN_TENANTS.TenantGroupHintIcon />
          ) : undefined,
          permissions: [
            {
              permission: DataPermission.COLLECTIONS,
              type: DataPermissionType.COLLECTIONS,
              toggleLabel,
              hasChildren,
              isDisabled,
              disabledTooltip,
              value,
              warning: getCollectionWarning(
                group.id,
                // Unjustified type cast. FIXME
                collection as ExpandedCollection,
                permissions,
              ),
              confirmations,
              options,
            },
          ],
        };
      })
      .filter(isNotNull);

    return {
      title: t`Permissions for ${collection.name}`,
      filterPlaceholder: t`Search for a group`,
      columns: [{ name: t`Group name` }, getCollectionAccessColumn(namespace)],
      entities,
    };
  },
);

const permissionsCollectionFilter = (collection: ExpandedCollection) =>
  !collection.is_personal;

function getDescendentCollections(
  collection: ExpandedCollection,
): ExpandedCollection[] {
  const subCollections =
    collection.children?.filter(permissionsCollectionFilter) || [];
  return subCollections.concat(...subCollections.map(getDescendentCollections));
}

function getPermissionsSet(
  collections: Collection[],
  permissions: CollectionPermissions,
  groupId: number,
) {
  const perms = collections.map((collection) =>
    getCollectionPermission(permissions, groupId, collection.id),
  );
  return new Set(perms);
}

function getCollectionWarning(
  groupId: number,
  collection: ExpandedCollection,
  permissions: CollectionPermissions,
) {
  if (!collection) {
    return null;
  }
  const collectionPerm = getCollectionPermission(
    permissions,
    groupId,
    collection.id,
  );
  const descendentCollections = getDescendentCollections(collection);
  const descendentPerms = getPermissionsSet(
    descendentCollections,
    permissions,
    groupId,
  );
  if (
    collectionPerm === DataPermissionValue.NONE &&
    (descendentPerms.has(DataPermissionValue.READ) ||
      descendentPerms.has(DataPermissionValue.WRITE))
  ) {
    return t`This group has permission to view at least one subcollection of this collection.`;
  } else if (
    collectionPerm === DataPermissionValue.READ &&
    descendentPerms.has(DataPermissionValue.WRITE)
  ) {
    return t`This group has permission to edit at least one subcollection of this collection.`;
  }

  return null;
}
