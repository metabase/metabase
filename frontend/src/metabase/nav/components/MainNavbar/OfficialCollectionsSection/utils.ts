import {
  isLibraryCollection,
  isSyncedCollection,
} from "metabase/common/collections/utils";
import type { NavbarCollection } from "metabase/nav/types";

type GetOfficialCollectionsOpts = {
  rootCollections: NavbarCollection[];
  isRemoteSyncEnabled: boolean;
};

export function getOfficialCollections({
  rootCollections,
  isRemoteSyncEnabled,
}: GetOfficialCollectionsOpts): NavbarCollection[] {
  return rootCollections.filter(
    (collection) =>
      !isLibraryCollection(collection) &&
      isSyncedCollection(collection, { isRemoteSyncEnabled }),
  );
}
