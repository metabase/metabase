import { useRegisterMetabotContextProvider } from "metabase/metabot";
import { isParameterValueEmpty } from "metabase-lib/v1/parameters/utils/parameter-values";
import type { MetabotDashboardFilterValue } from "metabase-types/api";

import { getDashboard, getParameterValues, getSelectedTab } from "../selectors";

export const useRegisterDashboardMetabotContext = () => {
  useRegisterMetabotContextProvider(async (state) => {
    const dashboard = getDashboard(state);
    if (!dashboard) {
      return {};
    }

    // a tab added in edit mode has a temporary negative id until the dashboard is saved
    const tab = getSelectedTab(state);
    const savedTab = tab && tab.id > 0 ? tab : null;
    // the values the cards ran with, not the drafts of a dashboard that doesn't apply filters automatically, and
    // an empty value as null, as the cards ran it. A refetch that keeps the values on screen, such as a refresh,
    // keeps the old map, which has no key for a filter added since, so each filter is read from it by id.
    const parameterValues = getParameterValues(state);
    const parameters: MetabotDashboardFilterValue[] = (
      dashboard.parameters ?? []
    ).map(({ id }) => {
      const value = parameterValues[id];
      return {
        id,
        value: value == null || isParameterValueEmpty(value) ? null : value,
      };
    });
    return {
      user_is_viewing: [
        {
          type: "dashboard",
          id: dashboard.id,
          ...(savedTab && { tab_id: savedTab.id }),
          parameters,
        },
      ],
    };
  }, []);
};
