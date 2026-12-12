import { getStatusIcon } from "metabase/common/moderation/utils";
import type { ModerationStatusIconProps } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getIsSyncedContentOfficial } from "metabase/settings";
import { FixedSizeIcon } from "metabase/ui";

export const ModerationStatusIcon = ({
  status,
  filled = false,
  ...iconProps
}: ModerationStatusIconProps) => {
  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);
  const { name: iconName, color: iconColor } = getStatusIcon(
    status ?? null,
    filled,
  );
  if (!iconName || isSyncedContentOfficial) {
    return null;
  }
  const reformattedIconProps = {
    ...iconProps,
    size:
      typeof iconProps.size === "string"
        ? parseInt(iconProps.size)
        : iconProps.size,
  };
  return (
    <FixedSizeIcon name={iconName} c={iconColor} {...reformattedIconProps} />
  );
};
