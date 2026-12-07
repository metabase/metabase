import { isSyncedCollection } from "metabase/common/collections/utils";
import type { NavbarCollection } from "metabase/nav/types";

import { isVisibleCollection } from "../CollectionTree";

type GetOfficialCollectionsOpts = {
  libraryCollection: NavbarCollection | undefined;
  rootCollections: NavbarCollection[];
  isRemoteSyncEnabled: boolean;
};

export function getOfficialCollections({
  libraryCollection,
  rootCollections,
  isRemoteSyncEnabled,
}: GetOfficialCollectionsOpts): NavbarCollection[] {
  const libraryCollections =
    libraryCollection != null && isVisibleCollection(libraryCollection)
      ? [libraryCollection]
      : [];

  return [...libraryCollections, ...rootCollections].filter((collection) =>
    isSyncedCollection(collection, { isRemoteSyncEnabled }),
  );
}
