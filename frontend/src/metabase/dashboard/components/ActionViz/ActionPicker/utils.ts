import _ from "underscore";

import type { Collection, WritebackAction } from "metabase-types/api";

import type { ModelActionMap } from "./types";

export const sortAndGroupModelActions = (
  modelActions?: WritebackAction[],
): ModelActionMap => {
  if (!modelActions) {
    return {};
  }

  const sortedActions = _.sortBy(modelActions, (a: WritebackAction) =>
    a.name.toLowerCase(),
  );
  const sortedGroupedActions = _.groupBy(sortedActions, "model_id");

  return sortedGroupedActions;
};

export const getModelActions = (
  actions: WritebackAction[],
): WritebackAction[] => actions.filter((action) => action.model_id != null);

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
