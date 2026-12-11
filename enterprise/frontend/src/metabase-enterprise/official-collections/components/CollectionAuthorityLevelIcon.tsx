import { OFFICIAL_COLLECTION } from "metabase/common/collections/constants";
import { isOfficialCollection } from "metabase/common/collections/utils";
import type { CollectionAuthorityLevelIconProps } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getIsSyncedContentOfficial } from "metabase/settings";
import { Icon } from "metabase/ui";
import { color } from "metabase/ui/utils/colors";

export const CollectionAuthorityLevelIcon = ({
  collection,
  tooltip = "default",
  archived,
  ...iconProps
}: CollectionAuthorityLevelIconProps) => {
  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);
  if (!isOfficialCollection(collection, { isSyncedContentOfficial })) {
    return null;
  }
  const levelColor = OFFICIAL_COLLECTION.color
    ? color(OFFICIAL_COLLECTION.color)
    : undefined;
  const iconColor = archived ? color("text-disabled") : levelColor;
  return (
    <Icon
      {...iconProps}
      name={OFFICIAL_COLLECTION.icon}
      tooltip={OFFICIAL_COLLECTION.tooltips?.[tooltip] || tooltip}
      style={{ color: iconColor }}
      data-testid={`${OFFICIAL_COLLECTION.type}-collection-marker`}
    />
  );
};
