import { t } from "ttag";

import { FormSwitch } from "metabase/forms";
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
      {library && <CollectionSwitch collection={library} />}
      <FormSwitch name="syncTransforms" label={t`Transforms`} />
      {otherCollections.map((collection) => (
        <CollectionSwitch key={collection.id} collection={collection} />
      ))}
    </CollectionList>
  );
}
