import { t } from "ttag";

import type { CollectionId, CollectionItem } from "metabase-types/api";

import { CollectionList } from "../CollectionList";

type TenantCollectionListProps = {
  collections: CollectionItem[];
  officialCollectionIds: ReadonlySet<CollectionId>;
};

export function TenantCollectionList({
  collections,
  officialCollectionIds,
}: TenantCollectionListProps) {
  return (
    <CollectionList
      title={t`Shared tenant collections to sync`}
      emptyMessage={t`There are no shared tenant collections yet.`}
      collections={collections}
      officialCollectionIds={officialCollectionIds}
    />
  );
}
