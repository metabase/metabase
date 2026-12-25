import type { Location } from "metabase/router";
import * as Urls from "metabase/urls";
import type { WritebackAction } from "metabase-types/api";

export function getParsedParams(
  location: Location,
): Urls.DataStudioMigrateModelActionsParams {
  const searchParams = new URLSearchParams(location.search);

  return {
    actionId: Urls.parseNumberParam(searchParams.get("action-id")),
  };
}

export function getModelActions(actions: WritebackAction[]): WritebackAction[] {
  return actions.filter((action) => action.model_id != null);
}
