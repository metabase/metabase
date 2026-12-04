import { useCallback } from "react";

import { getDashboard } from "metabase/api";
import { useDispatch } from "metabase/redux";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";
import type { CardId, DashboardId, DashboardTabId } from "metabase-types/api";

type DashboardQuestionLocation = {
  dashboardId: DashboardId;
  cardId: CardId;
  tabId?: DashboardTabId;
};

/**
 * Returns a function that opens the dashboard a question was just saved or
 * moved into, in edit mode and scrolled to the question's card. When the
 * dashboard can't be loaded, it still opens it, just without scrolling.
 */
export function useNavigateToDashboardQuestion() {
  const dispatch = useDispatch();
  const navigate = useNavigate();

  return useCallback(
    async ({ dashboardId, cardId, tabId }: DashboardQuestionLocation) => {
      // A cached dashboard may not have the card yet: creating a card doesn't
      // invalidate its dashboard.
      const dashboard = await dispatch(
        getDashboard.initiate(
          { id: dashboardId },
          { subscribe: false, forceRefetch: true },
        ),
      )
        .unwrap()
        .catch(() => undefined);
      const dashcard = dashboard?.dashcards.find(
        (dashcard) => dashcard.card_id === cardId,
      );
      navigate(
        Urls.dashboard(dashboard ?? { id: dashboardId }, {
          editMode: true,
          scrollToDashcard: dashcard?.id,
          tabId,
        }),
      );
    },
    [dispatch, navigate],
  );
}
