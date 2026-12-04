import { t } from "ttag";

import type { IconProps } from "metabase/ui";
import { Icon } from "metabase/ui";
import type { Collection } from "metabase-types/api";

import { getCollectionType } from "../utils";

interface Props extends Omit<IconProps, "name" | "tooltip"> {
  collection: Collection;
  entity:
    | "collection"
    | "question"
    | "model"
    | "dashboard"
    | "metric"
    | "product-analysis";
}

const getCollectionIconTooltipNames = () => ({
  collection: t`collection`,
  question: t`question`,
  model: t`model`,
  dashboard: t`dashboard`,
  metric: t`metric`,
  "product-analysis": t`product analysis`,
});

export function CollectionInstanceAnalyticsIcon({
  collection,
  entity,
  ...iconProps
}: Props) {
  const collectionType = getCollectionType(collection);

  if (collectionType.type !== "instance-analytics") {
    return null;
  }

  return (
    <Icon
      {...iconProps}
      flex="0 0 auto"
      name={collectionType.icon}
      tooltip={t`This is a read-only Usage Analytics ${getCollectionIconTooltipNames()[entity]}.`}
      data-testid="instance-analytics-collection-marker"
    />
  );
}
