import { t } from "ttag";

import { Text } from "metabase/ui";
import type { CollectionItem } from "metabase-types/api";

import { CollectionList } from "../CollectionList";
import { CollectionSwitch } from "../CollectionSwitch";

type TenantCollectionListProps = {
  collections: CollectionItem[];
};

export function TenantCollectionList({
  collections,
}: TenantCollectionListProps) {
  return (
    <CollectionList title={t`Shared tenant collections to sync`}>
      {collections.length === 0 && (
        <Text c="text-secondary">
          {t`There are no shared tenant collections yet.`}
        </Text>
      )}
      {collections.map((collection) => (
        <CollectionSwitch key={collection.id} collection={collection} />
      ))}
    </CollectionList>
  );
}
