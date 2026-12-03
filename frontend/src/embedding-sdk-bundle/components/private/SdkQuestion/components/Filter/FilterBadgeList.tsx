import { t } from "ttag";

import {
  type SDKFilterItem,
  useFilterData,
} from "embedding-sdk-bundle/components/private/SdkQuestion/components/Filter/hooks/use-filter-data";
import { BadgeList } from "embedding-sdk-bundle/components/private/SdkQuestion/components/util/BadgeList";
import { useLocale } from "metabase/common/hooks";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { PLUGIN_CONTENT_TRANSLATION } from "metabase/content-translation/plugins";
import { useStableClauseKeys } from "metabase/querying/common/use-stable-clause-keys";

export const FilterBadgeList = ({
  onAddItem,
  onSelectItem,
  onRemoveItem,
}: {
  onSelectItem?: (item: SDKFilterItem, index: number) => void;
  onAddItem?: () => void;
  onRemoveItem?: (item: SDKFilterItem) => void;
}) => {
  const filterItems = useFilterData();
  const keys = useStableClauseKeys(filterItems.map(({ filter }) => filter));
  const tc = useTranslateContent();
  const { locale } = useLocale();

  return (
    <BadgeList
      addButtonLabel={t`Add another filter`}
      items={filterItems.map((item, index) => ({
        id: keys[index],
        item,
        name: PLUGIN_CONTENT_TRANSLATION.translateColumnDisplayName({
          displayName: item.displayName,
          tc,
          locale,
        }),
      }))}
      onAddItem={onAddItem}
      onSelectItem={onSelectItem}
      onRemoveItem={onRemoveItem}
    />
  );
};
