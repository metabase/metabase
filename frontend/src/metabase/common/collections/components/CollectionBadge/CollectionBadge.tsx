import { getCollectionIcon } from "metabase/common/collections/utils";
import { Breadcrumb } from "metabase/common/components/Breadcrumb";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { useSelector } from "metabase/redux";
import {
  getIsRemoteSyncEnabled,
  getIsRemoteSyncMarkOfficial,
} from "metabase/settings";
import * as Urls from "metabase/urls";
import { getName } from "metabase/utils/name";
import type { CollectionEssentials } from "metabase-types/api";

type CollectionBadgeProps = {
  collection: CollectionEssentials;
  showTooltip?: boolean;
  onClick?: () => void;
};

export function CollectionBadge({
  collection,
  showTooltip,
  onClick,
}: CollectionBadgeProps) {
  const tc = useTranslateContent();
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const isRemoteSyncMarkOfficial = useSelector(getIsRemoteSyncMarkOfficial);
  const icon = getCollectionIcon(collection, {
    isRemoteSyncEnabled,
    isRemoteSyncMarkOfficial,
  });

  return (
    <Breadcrumb
      icon={icon.name}
      iconColor={icon.color}
      to={onClick ? undefined : Urls.collection(collection)}
      showTooltip={showTooltip}
      onClick={onClick}
    >
      {tc(getName(collection))}
    </Breadcrumb>
  );
}
