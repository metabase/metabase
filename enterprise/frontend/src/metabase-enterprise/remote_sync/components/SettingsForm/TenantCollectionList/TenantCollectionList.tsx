import { t } from "ttag";

import type { SyncableCollection } from "../../../types";
import { CollectionList } from "../CollectionList";

type TenantCollectionListProps = {
  collections: SyncableCollection[];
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
