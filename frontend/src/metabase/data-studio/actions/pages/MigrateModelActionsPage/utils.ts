import type { Location } from "metabase/router";
import * as Urls from "metabase/urls";
import type { SearchResult, WritebackActionId } from "metabase-types/api";

export function getParsedParams(
  location: Location,
): Urls.DataStudioMigrateModelActionsParams {
  const searchParams = new URLSearchParams(location.search);

  return {
    actionId: Urls.parseNumberParam(searchParams.get("action-id")),
  };
}

export function getModelActionResults(
  searchResults: SearchResult[],
  convertedActionIds: WritebackActionId[],
): SearchResult[] {
  return searchResults.filter(
    (result) =>
      result.model_id != null &&
      !convertedActionIds.includes(Number(result.id)),
  );
}
