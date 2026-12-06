import { useMemo } from "react";
import { t } from "ttag";

import { useListCollectionItemsQuery } from "metabase/api";
import { Text } from "metabase/ui";

import { CollectionTree } from "../CollectionTree";
import { ROOT_COLLECTIONS_REQUEST } from "../constants";
import { isOfficialTabCollection } from "../utils";

export function OfficialCollectionsTab() {
  const { data: rootCollections } = useListCollectionItemsQuery(
    ROOT_COLLECTIONS_REQUEST,
  );
  const collections = useMemo(
    () => rootCollections?.data.filter(isOfficialTabCollection),
    [rootCollections],
  );

  if (collections == null) {
    return null;
  }

  if (collections.length === 0) {
    return (
      <Text c="text-secondary" px="sm">{t`No official collections yet`}</Text>
    );
  }

  return (
    <CollectionTree
      collections={collections}
      aria-label="official-collection-tree"
    />
  );
}
