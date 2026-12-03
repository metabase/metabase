import { useEffect, useState } from "react";
import { t } from "ttag";

import { useToast } from "metabase/common/hooks";
import { useLocation, useNavigate } from "metabase/router";
import { isRecord } from "metabase-types/guards";

const JUST_CREATED_KEY = "productAnalysisJustCreated";

/**
 * Router state for the navigation from a new analysis to its saved URL. The
 * new analysis's page unmounts, so the saved page is the one that offers to
 * add the card to a dashboard.
 */
export const JUST_CREATED_STATE = { [JUST_CREATED_KEY]: true };

export const isJustCreated = (state: unknown): boolean =>
  typeof state === "object" && state !== null && JUST_CREATED_KEY in state;

const DISPLAY_OPEN_KEY = "productAnalysisDisplayOpen";

/**
 * `JUST_CREATED_STATE` for an analysis saved with its display panel open, so
 * the saved page opens it too.
 */
export const JUST_CREATED_WITH_DISPLAY_STATE = {
  ...JUST_CREATED_STATE,
  [DISPLAY_OPEN_KEY]: true,
};

export const isJustCreatedWithDisplay = (state: unknown): boolean =>
  isJustCreated(state) && isRecord(state) && DISPLAY_OPEN_KEY in state;

/**
 * Right after a new analysis is saved, shows the query builder's "Saved" toast
 * with an "Add this to a dashboard" action. Returns whether the dashboard
 * picker is open.
 */
export const useAddToDashboardToast = () => {
  const location = useLocation();
  const navigate = useNavigate();
  const [sendToast] = useToast();
  const [isPickerOpen, setIsPickerOpen] = useState(false);
  const isNewlyCreated = isJustCreated(location.state);

  useEffect(() => {
    if (!isNewlyCreated) {
      return;
    }
    sendToast({
      message: t`Saved`,
      actionLabel: t`Add this to a dashboard`,
      action: () => setIsPickerOpen(true),
    });
    // Drops the state, so neither this effect's next run nor a reload shows
    // the toast again.
    navigate(
      {
        pathname: location.pathname,
        search: location.search,
        hash: location.hash,
      },
      { replace: true },
    );
  }, [isNewlyCreated, sendToast, navigate, location]);

  return {
    isPickerOpen,
    closePicker: () => setIsPickerOpen(false),
  };
};
