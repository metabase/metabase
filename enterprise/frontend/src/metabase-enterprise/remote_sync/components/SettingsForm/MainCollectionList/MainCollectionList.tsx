import { t } from "ttag";

import type { SyncableCollection } from "../../../types";
import { CollectionList } from "../CollectionList";

type MainCollectionListProps = {
  collections: SyncableCollection[];
};

export function MainCollectionList({ collections }: MainCollectionListProps) {
  return (
    <CollectionList
      title={t`Collections to sync`}
      description={t`Library and transforms always sync.`}
      emptyMessage={t`There are no top-level collections yet.`}
      collections={collections}
    />
  );
}
