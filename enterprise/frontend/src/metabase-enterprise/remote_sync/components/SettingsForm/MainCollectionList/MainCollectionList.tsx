import { t } from "ttag";

import { Text } from "metabase/ui";
import type { CollectionItem } from "metabase-types/api";

import { CollectionList } from "../CollectionList";
import { CollectionSwitch } from "../CollectionSwitch";

type MainCollectionListProps = {
  collections: CollectionItem[];
};

export function MainCollectionList({ collections }: MainCollectionListProps) {
  const library = collections.find(({ type }) => type === "library");
  const otherCollections = collections.filter(({ type }) => type !== "library");

  return (
    <CollectionList title={t`Collections to sync`}>
      {collections.length === 0 && (
        <Text c="text-secondary">
          {t`There are no top-level collections yet.`}
        </Text>
      )}
      {library && <CollectionSwitch collection={library} />}
      {otherCollections.map((collection) => (
        <CollectionSwitch key={collection.id} collection={collection} />
      ))}
    </CollectionList>
  );
}
