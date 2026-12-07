import { t } from "ttag";

import type { NavbarCollection } from "metabase/nav/types";
import type { CollectionType } from "metabase-types/api";

function getLibrarySection(
  libraryCollections: NavbarCollection[],
  sectionType: CollectionType,
  sectionName: string,
): NavbarCollection | undefined {
  const sectionCollection = libraryCollections.find(
    (collection) =>
      collection.type === sectionType && collection.is_library_root,
  );
  if (sectionCollection) {
    return sectionCollection;
  }

  const children = libraryCollections.filter(
    (collection) =>
      collection.type === sectionType && !collection.is_library_root,
  );
  if (children.length === 0) {
    return undefined;
  }

  return {
    id: `synthetic-${sectionType}`,
    name: sectionName,
    type: sectionType,
    is_library_root: true,
    non_navigable: true,
    children,
  };
}

export function getLibraryTree(
  libraryCollections: NavbarCollection[],
): NavbarCollection[] {
  return [
    getLibrarySection(libraryCollections, "library-data", t`Data`),
    getLibrarySection(libraryCollections, "library-metrics", t`Metrics`),
    getLibrarySection(libraryCollections, "library-dashboards", t`Dashboards`),
  ].filter((section) => section != null);
}
