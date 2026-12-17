import { t } from "ttag";

import { INSTANCE_ANALYTICS_COLLECTION } from "metabase/common/collections/constants";
import { isInstanceAnalyticsCollection } from "metabase/common/collections/utils";
import type { CollectionInstanceAnalyticsIconProps } from "metabase/plugins";
import { Icon } from "metabase/ui";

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
}: CollectionInstanceAnalyticsIconProps) {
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
