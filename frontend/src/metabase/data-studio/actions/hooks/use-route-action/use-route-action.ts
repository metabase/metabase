import { t } from "ttag";

import { skipToken, useGetActionQuery } from "metabase/api";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import type { WritebackAction } from "metabase-types/api";
import { isHttpActionType } from "metabase-types/guards";

type RouteActionResult = {
  action: WritebackAction | undefined;
  isLoading: boolean;
  error: unknown;
};

/** The query or implicit action of the `:actionId` route segment; an HTTP action has pages of its own. */
export function useRouteAction(): RouteActionResult {
  const params = useParams<{ actionId: string }>();
  const actionId = Urls.extractEntityId(params.actionId);
  const {
    currentData: action,
    isFetching,
    error,
  } = useGetActionQuery(actionId != null ? { id: actionId } : skipToken);
  const isLoading = action === undefined && isFetching;
  const isNotFound = !isLoading && error === undefined && action === undefined;
  const isHttp = action !== undefined && isHttpActionType(action.type);

  return {
    action: isHttp ? undefined : action,
    isLoading,
    error: isHttp || isNotFound ? t`Action not found.` : error,
  };
}
