import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { useListDataAppsQuery } from "metabase-enterprise/api";

import { isDataAppOpenable } from "../utils";

export function useIsDataAppsNavbarTabVisible(): boolean {
  const isAdmin = useSelector(getUserIsAdmin);
  const { isLoading, hasOpenableDataApps } = useListDataAppsQuery(undefined, {
    selectFromResult: ({ data, isLoading }) => ({
      isLoading,
      hasOpenableDataApps: data?.some(isDataAppOpenable) ?? false,
    }),
  });

  return !isLoading && (isAdmin || hasOpenableDataApps);
}
