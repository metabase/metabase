import {
  skipToken,
  useGetCollectionQuery,
  useGetDashboardQuery,
} from "metabase/api";
import { useTranslateContent } from "metabase/content-translation/hooks";
import * as Urls from "metabase/urls";
import type { CollectionId, DashboardId } from "metabase-types/api";

import { collectionToCrumbs } from "../../utils";
import { CollectionBreadcrumbTrail } from "../CollectionBreadcrumbTrail";

type CollectionBreadcrumbsProps = {
  collectionId?: CollectionId;
  dashboardId?: DashboardId;
  truncateLongestFirst?: boolean;
};

export function CollectionBreadcrumbs({
  collectionId = "root",
  dashboardId,
  truncateLongestFirst,
}: CollectionBreadcrumbsProps) {
  const { data: collection } = useGetCollectionQuery({ id: collectionId });
  const { data: dashboard } = useGetDashboardQuery(
    dashboardId != null ? { id: dashboardId } : skipToken,
  );
  const tc = useTranslateContent();

  if (!collection) {
    return null;
  }

  return (
    <CollectionBreadcrumbTrail
      path={collectionToCrumbs({ collection })}
      terminal={
        dashboardId != null && dashboard
          ? {
              kind: "static",
              key: `dashboard-${dashboard.id}`,
              icon: "dashboard",
              label: tc(dashboard.name),
              to: Urls.dashboard(dashboard),
            }
          : undefined
      }
      truncateLongestFirst={truncateLongestFirst}
    />
  );
}
