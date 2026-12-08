import { t } from "ttag";

import type { CollectionId, CollectionItem } from "metabase-types/api";

import { CollectionList } from "../CollectionList";

type MainCollectionListProps = {
  collections: CollectionItem[];
  officialCollectionIds: ReadonlySet<CollectionId>;
};

export function MainCollectionList({
  collections,
  officialCollectionIds,
}: MainCollectionListProps) {
  return (
    <CollectionList
      title={t`Collections to sync`}
      description={t`Library and transforms always sync.`}
      emptyMessage={t`There are no top-level collections yet.`}
      collections={collections}
      officialCollectionIds={officialCollectionIds}
    />
  );
}
