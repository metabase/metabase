import { t } from "ttag";

import type { CollectionTreeItem } from "metabase/common/collections/utils";
import {
  buildCollectionTree,
  getCollectionIcon,
  isExamplesCollection,
  isLibraryCollection,
} from "metabase/common/collections/utils";
import type { Collection, CollectionId } from "metabase-types/api";

type GetTabCollectionsOpts = {
  tree: CollectionTreeItem[];
  isTenantUser: boolean;
  tenantCollectionId: CollectionId | null | undefined;
  sharedTenantCollections: Collection[] | undefined;
};

export function getTabCollections({
  tree,
  isTenantUser,
  tenantCollectionId,
  sharedTenantCollections,
}: GetTabCollectionsOpts): CollectionTreeItem[] {
  const regularCollections = tree.filter(
    (collection) =>
      !isExamplesCollection(collection) && !isLibraryCollection(collection),
  );

  if (!isTenantUser || tenantCollectionId == null) {
    return regularCollections;
  }

  const tenantCollection: CollectionTreeItem = {
    id: tenantCollectionId,
    name: t`Our data`,
    description: null,
    can_write: true,
    can_restore: false,
    can_delete: false,
    archived: false,
    namespace: null,
    location: "/",
    icon: getCollectionIcon({ id: tenantCollectionId }),
    children: [],
  };

  return [
    ...buildCollectionTree(sharedTenantCollections),
    tenantCollection,
    ...regularCollections,
  ];
}
