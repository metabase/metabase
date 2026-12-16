import { t } from "ttag";

import type { CollectionItem } from "metabase-types/api";

import { CollectionList } from "../CollectionList";

type TenantCollectionListProps = {
  collections: CollectionItem[];
};

export function TenantCollectionList({
  collections,
}: TenantCollectionListProps) {
  return (
    <CollectionList
      title={t`Shared tenant collections to sync`}
      emptyMessage={t`There are no shared tenant collections yet.`}
      collections={collections}
    />
  );
}
