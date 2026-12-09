import {
  getCollectionPathAsArray,
  isLibraryRootOrSubCollection,
} from "metabase/common/collections/utils";
import * as Urls from "metabase/urls";
import type { Collection } from "metabase-types/api";

export function getCollectionLocationUrl(collection: Collection): string {
  const expandedIds = getCollectionPathAsArray(collection);
  if (collection.namespace === "snippets") {
    return Urls.dataStudioSnippets({ expandedIds });
  }
  if (collection.namespace === "data-actions") {
    return Urls.dataStudioActions({ expandedIds });
  }
  if (
    collection.type !== "library-dashboards" &&
    isLibraryRootOrSubCollection(collection)
  ) {
    return Urls.dataStudioLibrary({ expandedIds });
  }
  return Urls.collection(collection);
}
