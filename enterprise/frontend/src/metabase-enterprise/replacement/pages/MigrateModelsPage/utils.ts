import type { Location } from "metabase/router";
import * as Urls from "metabase/urls";

export function getParsedParams(
  location: Location,
): Urls.TransformMigrateModelsParams {
  const searchParams = new URLSearchParams(location.search);

  return {
    modelId: Urls.parseNumberParam(searchParams.get("model-id")),
  };
}
