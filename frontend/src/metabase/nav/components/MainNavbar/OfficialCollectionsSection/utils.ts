import {
  isLibraryRootOrSubCollection,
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
      !isLibraryRootOrSubCollection(collection) &&
      isSyncedCollection(collection, { isRemoteSyncEnabled }),
  );
}
