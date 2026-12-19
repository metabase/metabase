import _ from "underscore";

import type {
  Collection,
  CollectionId,
  WritebackAction,
} from "metabase-types/api";

import type { CollectionActionMap } from "./types";

const ROOT_COLLECTION_ID: CollectionId = "root";

export const getActionCollectionId = (action: WritebackAction): CollectionId =>
  action.collection_id ?? ROOT_COLLECTION_ID;

export const sortAndGroupActions = (
  actions?: WritebackAction[],
): CollectionActionMap => {
  if (!actions) {
    return {};
  }

  const sortedActions = _.sortBy(actions, (action) =>
    action.name.toLowerCase(),
  );

  return _.groupBy(sortedActions, getActionCollectionId);
};

export const sortCollections = (collections: Collection[]): Collection[] =>
  _.sortBy(collections, (collection) => [
    collection.id === ROOT_COLLECTION_ID ? 0 : 1,
    collection.name.toLowerCase(),
  ]);
