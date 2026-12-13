import { isRootCollection } from "metabase/common/collections/utils";
import type { BreadcrumbCrumb } from "metabase/nav/components/CollectionBreadcrumbTrail/types";
import type {
  Collection,
  CollectionEssentials,
  CollectionId,
} from "metabase-types/api";

type GetCollectionListOpts = {
  collection: Collection;
  baseCollectionId?: CollectionId | null;
};

export const getCollectionList = ({
  collection,
  baseCollectionId = null,
}: GetCollectionListOpts) => {
  // baseCollectionId can be either a numeric or entity id
  if (
    baseCollectionId &&
    (collection.id === baseCollectionId ||
      collection.entity_id === baseCollectionId)
  ) {
    return [];
  }

  const ancestors = collection.effective_ancestors || [];
  const hasRoot = ancestors[0] && isRootCollection(ancestors[0]);
  const [_root, ...crumbsWithoutRoot] = ancestors;

  const baseIndex = baseCollectionId
    ? ancestors.findIndex((part) => part.id === baseCollectionId)
    : -1;

  if (baseIndex >= 0) {
    return ancestors.slice(baseIndex);
  } else {
    return hasRoot ? crumbsWithoutRoot : ancestors;
  }
};

type CollectionToCrumbsOpts = GetCollectionListOpts & {
  onClick?: (collection: CollectionEssentials) => void;
};

export const collectionToCrumbs = ({
  collection,
  baseCollectionId = null,
  onClick,
}: CollectionToCrumbsOpts): BreadcrumbCrumb[] =>
  [...getCollectionList({ collection, baseCollectionId }), collection].map(
    (part) => ({
      kind: "collection" as const,
      collection: part,
      onClick: onClick ? () => onClick(part) : undefined,
    }),
  );
