import { useRouteAction } from "metabase/data-studio/actions/hooks/use-route-action";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";

import { useRouteDataTest } from "../use-route-data-test";

type ActionTestRouteParams = {
  actionId: string;
};

export function useRouteActionTest() {
  const params = useParams<ActionTestRouteParams>();
  const actionId = Urls.extractEntityId(params.actionId);
  const {
    action,
    isLoading: isLoadingAction,
    error: actionError,
  } = useRouteAction();
  const {
    test,
    isLoading: isLoadingTest,
    error: testError,
  } = useRouteDataTest("action", actionId);

  return {
    action,
    test,
    isLoading: isLoadingAction || isLoadingTest,
    error: actionError ?? testError,
  };
}
