import { t } from "ttag";

import { skipToken } from "metabase/api";
import { useActionDatabases } from "metabase/data-studio/actions/hooks/use-action-databases";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import {
  useGetDataAppActionQuery,
  useGetDataAppQuery,
} from "metabase-enterprise/api";

/** The app and the action of the route, of any type, and the databases a query action's pages need. */
export function useRouteDataAppAction() {
  const params = useParams<{ slug: string; actionId: string }>();
  const slug = params.slug ?? "";
  const actionId = Urls.extractEntityId(params.actionId);
  const {
    data: app,
    isLoading: isLoadingApp,
    error: appError,
  } = useGetDataAppQuery(slug);
  const {
    currentData,
    isFetching: isFetchingAction,
    error: actionFetchError,
  } = useGetDataAppActionQuery(actionId != null ? { id: actionId } : skipToken);
  const {
    databases,
    isLoading: isLoadingDatabases,
    error: databasesError,
  } = useActionDatabases();

  const action = currentData;
  const isLoadingAction = currentData === undefined && isFetchingAction;
  const isActionNotFound =
    !isLoadingAction && actionFetchError === undefined && action === undefined;
  const actionError = isActionNotFound
    ? t`Action not found.`
    : actionFetchError;

  return {
    app,
    action,
    databases,
    isLoading: isLoadingApp || isLoadingAction || isLoadingDatabases,
    error: appError ?? actionError ?? databasesError,
  };
}
