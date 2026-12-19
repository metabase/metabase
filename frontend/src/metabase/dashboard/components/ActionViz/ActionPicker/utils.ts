import _ from "underscore";

import type { Collection, WritebackAction } from "metabase-types/api";

import type { ModelActionMap } from "./types";

export const sortAndGroupActions = (
  actions?: WritebackAction[],
): ModelActionMap => {
  if (!actions) {
    return {};
  }

  const sortedActions = _.sortBy(actions, (a: WritebackAction) =>
    a.name.toLowerCase(),
  );
  const sortedGroupedActions = _.groupBy(sortedActions, "model_id");

  return sortedGroupedActions;
};

/**
 * The unarchived actions without a model in the data actions root or one of `dataActionCollections`, sorted by name.
 */
export const getDataActions = (
  actions: WritebackAction[],
  dataActionCollections: Collection[],
): WritebackAction[] => {
  const collectionIds = new Set(
    dataActionCollections.map((collection) => collection.id),
  );
  return _.sortBy(
    actions.filter(
      (action) =>
        !action.archived &&
        action.model_id == null &&
        (action.collection_id == null ||
          collectionIds.has(action.collection_id)),
    ),
    (action) => action.name.toLowerCase(),
  );
};
