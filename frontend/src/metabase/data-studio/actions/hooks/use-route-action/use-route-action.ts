import { t } from "ttag";

import { skipToken, useGetDataStudioActionQuery } from "metabase/api";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import type { DataStudioAction, WritebackAction } from "metabase-types/api";
import { isHttpAction } from "metabase-types/guards";

type RouteActionResult<A> = {
  action: A | undefined;
  isLoading: boolean;
  error: unknown;
};

/** The action of the `:actionId` route segment, of any type. */
function useRouteDataStudioAction(): RouteActionResult<DataStudioAction> {
  const params = useParams<{ actionId: string }>();
  const actionId = Urls.extractEntityId(params.actionId);
  const {
    currentData: action,
    isFetching,
    error,
  } = useGetDataStudioActionQuery(
    actionId != null ? { id: actionId } : skipToken,
  );
  const isLoading = action === undefined && isFetching;
  const isNotFound = !isLoading && error === undefined && action === undefined;

  return {
    action,
    isLoading,
    error: isNotFound ? t`Action not found.` : error,
  };
}

/** The query or implicit action of the `:actionId` route segment; an HTTP action has pages of its own. */
export function useRouteAction(): RouteActionResult<WritebackAction> {
  const { action, isLoading, error } = useRouteDataStudioAction();
  const isHttp = action !== undefined && isHttpAction(action);

  return {
    action: action === undefined || isHttpAction(action) ? undefined : action,
    isLoading,
    error: isHttp ? t`Action not found.` : error,
  };
}
