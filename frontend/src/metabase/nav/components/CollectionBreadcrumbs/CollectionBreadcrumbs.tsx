import { useGetCollectionQuery } from "metabase/api";
import { useTranslateContent } from "metabase/content-translation/hooks";
import * as Urls from "metabase/urls";
import type { CollectionId, Dashboard } from "metabase-types/api";

import { CollectionBreadcrumbTrail } from "../CollectionBreadcrumbTrail";

import { collectionToCrumbs } from "./utils";

type CollectionBreadcrumbsProps = {
  collectionId?: CollectionId;
  dashboard?: Dashboard;
  truncateLongestFirst?: boolean;
};

export function CollectionBreadcrumbs({
  collectionId = "root",
  dashboard,
  truncateLongestFirst,
}: CollectionBreadcrumbsProps) {
  const { data: collection } = useGetCollectionQuery({ id: collectionId });
  const tc = useTranslateContent();

  if (!collection) {
    return null;
  }

  return (
    <CollectionBreadcrumbTrail
      path={collectionToCrumbs({ collection })}
      terminal={
        dashboard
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
