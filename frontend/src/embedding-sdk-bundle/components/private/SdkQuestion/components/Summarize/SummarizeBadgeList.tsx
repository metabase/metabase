import { t } from "ttag";

import { useStableClauseKeys } from "metabase/querying/common/use-stable-clause-keys";

import { BadgeList, type BadgeListProps } from "../util/BadgeList";

import {
  type SDKAggregationItem,
  useSummarizeData,
} from "./use-summarize-data";

export const SummarizeBadgeList = ({
  onSelectItem,
  onAddItem,
  onRemoveItem,
}: Pick<
  BadgeListProps<SDKAggregationItem>,
  "onRemoveItem" | "onAddItem" | "onSelectItem"
>) => {
  const aggregationItems = useSummarizeData();
  const keys = useStableClauseKeys(
    aggregationItems.map(({ aggregation }) => aggregation),
  );

  return (
    <BadgeList
      items={aggregationItems.map((item, index) => ({
        id: keys[index],
        item,
        name: item.displayName,
      }))}
      addButtonLabel={t`Add another summary`}
      onSelectItem={onSelectItem}
      onAddItem={onAddItem}
      onRemoveItem={onRemoveItem}
    />
  );
};
