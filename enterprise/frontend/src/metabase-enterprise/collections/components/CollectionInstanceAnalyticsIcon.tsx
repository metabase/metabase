import { t } from "ttag";

import type { IconProps } from "metabase/ui";
import { Icon } from "metabase/ui";
import type { Collection } from "metabase-types/api";

import { INSTANCE_ANALYTICS_COLLECTION } from "../constants";
import { isInstanceAnalyticsCollection } from "../utils";

interface Props extends Omit<IconProps, "name" | "tooltip"> {
  collection: Collection;
  entity: "collection" | "question" | "model" | "dashboard" | "metric";
}

const getCollectionIconTooltipNames = () => ({
  collection: t`collection`,
  question: t`question`,
  model: t`model`,
  dashboard: t`dashboard`,
  metric: t`metric`,
});

export function CollectionInstanceAnalyticsIcon({
  collection,
  entity,
  ...iconProps
}: Props) {
  if (!isInstanceAnalyticsCollection(collection)) {
    return null;
  }

  return (
    <Icon
      {...iconProps}
      flex="0 0 auto"
      name={INSTANCE_ANALYTICS_COLLECTION.icon}
      tooltip={t`This is a read-only Usage Analytics ${getCollectionIconTooltipNames()[entity]}.`}
      data-testid="instance-analytics-collection-marker"
    />
  );
}
