import { useCallback, useEffect, useState } from "react";
import { usePrevious, useUnmount } from "react-use";

import { useSdkDispatch, useSdkStore } from "embedding-sdk-bundle/store";
import { cancelFetchDashboardCardData } from "metabase/dashboard/actions/data-fetching";
import { getNewCardUrl } from "metabase/dashboard/actions/getNewCardUrl";
import type { NavigateToNewCardFromDashboardOpts } from "metabase/dashboard/components/DashCard/types";
import { selectQuestionFromCardBuilder } from "metabase/metadata-store";
import { navigateBackToDashboard } from "metabase/query_builder";
import {
  NAVIGATE_TO_NEW_CARD,
  reset as dashboardReset,
} from "metabase/redux/dashboard";
import type { StoreDashboard } from "metabase/redux/store";
import * as Urls from "metabase/urls";
import { isJWT } from "metabase/utils/jwt";
import { parseNumber } from "metabase/utils/number";
import type Question from "metabase-lib/v1/Question";
import {
  type DashboardId,
  type QuestionDashboardCard,
  isBaseEntityID,
} from "metabase-types/api";

export const useCommonDashboardParams = ({
  dashboardId,
}: {
  dashboardId: DashboardId | null;
}) => {
  const dispatch = useSdkDispatch();
  const store = useSdkStore();

  const [adhocQuestionUrl, setAdhocQuestionUrl] = useState<string | null>(null);

  const previousDashboardId = usePrevious(dashboardId);

  useUnmount(() => {
    dispatch(cancelFetchDashboardCardData());
    dispatch(dashboardReset()); // reset "isNavigatingBackToDashboard" state
  });

  useEffect(() => {
    if (previousDashboardId && dashboardId !== previousDashboardId) {
      dispatch(dashboardReset()); // reset "isNavigatingBackToDashboard" state
      setAdhocQuestionUrl(null);
    }
  }, [dashboardId, dispatch, previousDashboardId]);

  const handleNavigateToNewCardFromDashboard = useCallback(
    ({
      nextCard,
      previousCard,
      dashcard,
      objectId,
    }: NavigateToNewCardFromDashboardOpts) => {
      const state = store.getState();
      const buildQuestion = selectQuestionFromCardBuilder(state);
      const { dashboards, parameterValues } = state.dashboard;

      if (dashboardId === null) {
        return;
      }

      const dashboard = findDashboardById(dashboardId, dashboards);

      if (dashboard) {
        const url = getNewCardUrl({
          buildQuestion,
          dashboard,
          parameterValues,
          nextCard,
          previousCard,
          // Unjustified type cast. FIXME
          dashcard: dashcard as QuestionDashboardCard,
          objectId,
        });

        if (url) {
          dispatch({
            type: NAVIGATE_TO_NEW_CARD,
            payload: {
              id: dashboard.id,
              name: dashboard.name,
              model: "dashboard",
            },
          });
          setAdhocQuestionUrl(url);
        }
      }
    },
    [dashboardId, dispatch, store],
  );

  const handleNavigateBackToDashboard = useCallback(() => {
    dispatch(navigateBackToDashboard(dashboardId)); // set global state for cases when navigate back from question with empty results

    setAdhocQuestionUrl(null);
  }, [dashboardId, dispatch]);

  const onEditQuestion = useCallback(
    (question: Question) => {
      const state = store.getState();
      const { dashboards } = state.dashboard;

      if (dashboardId === null) {
        return;
      }

      const dashboard = findDashboardById(dashboardId, dashboards);

      if (dashboard) {
        dispatch({
          type: NAVIGATE_TO_NEW_CARD,
          payload: {
            id: dashboard.id,
            name: dashboard.name,
            model: "dashboard",
          },
        });
        setAdhocQuestionUrl(Urls.card(question.card()));
      }
    },
    [dashboardId, dispatch, store],
  );

  return {
    adhocQuestionUrl,
    onNavigateBackToDashboard: handleNavigateBackToDashboard,
    onEditQuestion,
    onNavigateToNewCardFromDashboard: handleNavigateToNewCardFromDashboard,
  };
};

const findDashboardById = (
  dashboardId: DashboardId,
  dashboards: Record<DashboardId, StoreDashboard>,
): StoreDashboard | null => {
  // Lookup via entity ids.
  // Dashboards are a mapping of numeric id to dashboard.
  if (isBaseEntityID(dashboardId)) {
    return (
      Object.values(dashboards).find(
        (dashboard) => dashboard.entity_id === dashboardId,
      ) ?? null
    );
  }

  if (isNumericStringOrNumber(dashboardId) || isJWT(dashboardId)) {
    return dashboards[dashboardId] ?? null;
  }

  return null;
};

function isNumericStringOrNumber(value: string | number): boolean {
  return parseNumber(String(value)) !== null;
}
