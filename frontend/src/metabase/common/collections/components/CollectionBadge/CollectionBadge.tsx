import { useGetCollectionQuery } from "metabase/api";
import { isRegularCollection } from "metabase/common/collections/utils";
import { Breadcrumb } from "metabase/common/components/Breadcrumb";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { useGetIcon } from "metabase/hooks/use-icon";
import { useSelector } from "metabase/redux";
import { getIsSyncedContentOfficial } from "metabase/settings";
import { modelToUrl } from "metabase/urls/modelToUrl";
import { getName } from "metabase/utils/name";
import type {
  CollectionId,
  Collection as CollectionType,
} from "metabase-types/api";

const IRREGULAR_ICON_WIDTH = 16;
const IRREGULAR_ICON_PROPS = {
  width: IRREGULAR_ICON_WIDTH,
  height: 16,

  // Workaround: if a CollectionBadge icon has a tooltip, the default offset x is incorrect
  targetOffsetX: IRREGULAR_ICON_WIDTH,
};

type CollectionBadgeInnerProps = {
  collection: CollectionType;
  showTooltip?: boolean;
  onClick?: () => void;
};

const CollectionBadgeInner = ({
  collection,
  showTooltip,
  onClick,
}: CollectionBadgeInnerProps) => {
  const tc = useTranslateContent();
  const getIcon = useGetIcon();
  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);

  if (!collection) {
    return null;
  }

  const isRegular = isRegularCollection(collection, {
    isSyncedContentOfficial,
  });
  const icon = {
    ...getIcon({ ...collection, model: "collection" }),
    ...(isRegular ? { size: 16 } : IRREGULAR_ICON_PROPS),
  };

  return (
    <Breadcrumb
      icon={icon.name}
      iconColor={icon.color}
      showTooltip={showTooltip}
      to={
        onClick ? undefined : modelToUrl({ model: "collection", ...collection })
      }
      onClick={onClick}
    >
      {tc(getName(collection))}
    </Breadcrumb>
  );
};

type CollectionBadgeProps = {
  collectionId?: CollectionId;
  showTooltip?: boolean;
  onClick?: () => void;
};

export const CollectionBadge = ({
  collectionId,
  showTooltip,
  onClick,
}: CollectionBadgeProps) => {
  const { data: collection } = useGetCollectionQuery({
    id: collectionId || "root",
  });
  if (!collection) {
    return null;
  }
  return (
    <CollectionBadgeInner
      collection={collection}
      showTooltip={showTooltip}
      onClick={onClick}
    />
  );
};
