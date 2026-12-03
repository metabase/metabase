import { t } from "ttag";

import type { CollectionItem } from "metabase-types/api";

import { CollectionList } from "../CollectionList";

type MainCollectionListProps = {
  collections: CollectionItem[];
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
