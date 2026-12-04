import { useMemo } from "react";
import _ from "underscore";

import { PLUGIN_DATA_APPS } from "metabase/plugins";
import type { BaseEntityId, DataApp } from "metabase-types/api";

export type HttpActionUsages = Map<BaseEntityId, DataApp[]>;

/**
 * The data apps that list each HTTP action in their allowed actions, by the action's entity id. The map is empty while
 * the apps load, and always without the data apps feature.
 */
export function useHttpActionUsages() {
  const {
    data: apps,
    isLoading,
    error,
  } = PLUGIN_DATA_APPS.useDataApps({ skip: false });
  const usages = useMemo(() => getHttpActionUsages(apps ?? []), [apps]);

  return { usages, isLoading, error };
}

function getHttpActionUsages(apps: DataApp[]): HttpActionUsages {
  const actionIds = _.uniq(apps.flatMap((app) => app.allowed_actions));
  return new Map(
    actionIds.map((actionId) => [
      actionId,
      apps.filter((app) => app.allowed_actions.includes(actionId)),
    ]),
  );
}
