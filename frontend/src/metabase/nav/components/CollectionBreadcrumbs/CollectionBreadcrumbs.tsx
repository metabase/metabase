import { useGetCollectionQuery } from "metabase/api";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { CollectionBreadcrumbTrail } from "metabase/nav/components/CollectionBreadcrumbTrail";
import * as Urls from "metabase/urls";
import type {
  CollectionEssentials,
  CollectionId,
  Dashboard,
} from "metabase-types/api";

import { collectionToCrumbs } from "./utils";

type CollectionBreadcrumbsProps = {
  collectionId?: CollectionId;
  baseCollectionId?: CollectionId | null;
  dashboard?: Dashboard;
  truncateLongestFirst?: boolean;
  onClick?: (collection: CollectionEssentials) => void;
};

export function CollectionBreadcrumbs({
  collectionId = "root",
  baseCollectionId = null,
  dashboard,
  truncateLongestFirst,
  onClick,
}: CollectionBreadcrumbsProps) {
  const { data: collection } = useGetCollectionQuery({ id: collectionId });
  const tc = useTranslateContent();

  if (!collection) {
    return null;
  }

  return (
    <CollectionBreadcrumbTrail
      path={collectionToCrumbs({ collection, baseCollectionId, onClick })}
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
