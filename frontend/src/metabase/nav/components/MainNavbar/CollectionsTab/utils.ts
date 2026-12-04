import { t } from "ttag";

import {
  isExamplesCollection,
  isLibraryCollection,
  isRootPersonalCollection,
} from "metabase/common/collections/utils";
import type { NavbarCollection } from "metabase/nav/types";
import type { CollectionId } from "metabase-types/api";

import { isOfficialTabCollection } from "../utils";

type GetTabCollectionsOpts = {
  rootCollection: NavbarCollection | undefined;
  rootCollections: NavbarCollection[];
  sharedTenantCollections: NavbarCollection[] | undefined;
  tenantCollectionId: CollectionId | null | undefined;
  isTenantUser: boolean;
  isRemoteSyncEnabled: boolean;
};

export function getTabCollections({
  rootCollection,
  rootCollections,
  sharedTenantCollections = [],
  tenantCollectionId,
  isTenantUser,
  isRemoteSyncEnabled,
}: GetTabCollectionsOpts): NavbarCollection[] {
  const regularCollections = rootCollections.filter(
    (collection) =>
      !isExamplesCollection(collection) &&
      !isLibraryCollection(collection) &&
      !(isRemoteSyncEnabled && isOfficialTabCollection(collection)),
  );
  const collections = [
    ...(rootCollection ? [rootCollection] : []),
    ...regularCollections.filter(isRootPersonalCollection),
    ...regularCollections.filter(
      (collection) => !isRootPersonalCollection(collection),
    ),
  ];

  if (!isTenantUser || tenantCollectionId == null) {
    return collections;
  }

  return [
    ...sharedTenantCollections,
    { id: tenantCollectionId, name: t`Our data`, can_write: true },
    ...collections,
  ];
}
