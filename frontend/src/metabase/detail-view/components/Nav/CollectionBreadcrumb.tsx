import { CollectionBadge } from "metabase/common/collections/components/CollectionBadge";
import type { CollectionEssentials } from "metabase-types/api";

import { Separator } from "./Separator";

type CollectionBreadcrumbProps = {
  collection: CollectionEssentials;
};

export const CollectionBreadcrumb = ({
  collection,
}: CollectionBreadcrumbProps) => (
  <>
    <CollectionBadge collection={collection} showTooltip />

    <Separator />
  </>
);
