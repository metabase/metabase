import { FormSwitch } from "metabase/forms";
import type { CollectionItem } from "metabase-types/api";

type CollectionSwitchProps = {
  collection: CollectionItem;
};

export function CollectionSwitch({ collection }: CollectionSwitchProps) {
  return (
    <FormSwitch
      name={`collectionIds.${collection.id}`}
      label={collection.name}
    />
  );
}
