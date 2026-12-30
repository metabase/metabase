import { Fragment, type JSX } from "react";
import { t } from "ttag";

import { skipToken, useListCollectionItemsQuery } from "metabase/api";
import { PERSONAL_COLLECTIONS } from "metabase/common/collections/constants";
import { EmptyState } from "metabase/common/components/EmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { SelectList } from "metabase/common/components/SelectList";
import { ListSkeleton } from "metabase/common/components/Skeletons";
import { getVisibleStatusIcon } from "metabase/common/moderation/utils";
import { useTranslateContent } from "metabase/content-translation/hooks";
import type { DataSource } from "metabase/embedding-sdk/types/components/data-picker";
import { useSelector } from "metabase/redux";
import { getIsSyncedContentOfficial } from "metabase/settings";
import { Box } from "metabase/ui";
import type { CollectionId, DatabaseId } from "metabase-types/api";

import type { SavedEntityType } from "../types";

import SavedEntityListS from "./SavedEntityList.module.css";
import { CARD_INFO } from "./constants";

interface SavedEntityListProps {
  type: SavedEntityType;
  selectedSource?: DataSource;
  databaseId?: DatabaseId | null;
  collectionId?: CollectionId;
  onSelect: (source: DataSource) => void;
}

export const SavedEntityList = ({
  type,
  selectedSource,
  databaseId,
  collectionId,
  onSelect,
}: SavedEntityListProps): JSX.Element => {
  const tc = useTranslateContent();
  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);
  const emptyState = (
    <Box m="7.5rem 0">
      <EmptyState message={t`Nothing here`} />
    </Box>
  );

  const isVirtualCollection = collectionId === PERSONAL_COLLECTIONS.id;

  const { currentData, error, isFetching } = useListCollectionItemsQuery(
    collectionId != null && !isVirtualCollection
      ? {
          id: collectionId,
          models: [CARD_INFO[type].model],
          "sort-column": "name",
          "sort-direction": "asc",
        }
      : skipToken,
  );
  const list = currentData?.data ?? [];
  const filteredList = databaseId
    ? // When `databaseId` is provided, we're joining data, so we need to filter out items that don't belong to the current database
      list.filter((collectionItem) => collectionItem.database_id === databaseId)
    : list;

  return (
    <Box p="sm" w="100%">
      <SelectList className={SavedEntityListS.SavedEntityListRoot}>
        <LoadingAndErrorWrapper
          className={SavedEntityListS.LoadingWrapper}
          loading={collectionId == null || (isFetching && !currentData)}
          error={error}
          loader={<ListSkeleton rows={8} p="sm" gap={16} />}
        >
          <Fragment>
            {filteredList.map((collectionItem) => {
              const { id, name, moderated_status } = collectionItem;
              const source: DataSource =
                type === "table" ? { type: "table", id } : { type: "card", id };

              return (
                <SelectList.Item
                  classNames={{
                    root: SavedEntityListS.SavedEntityListItem,
                    icon: SavedEntityListS.SavedEntityListItemIcon,
                  }}
                  key={id}
                  id={id}
                  isSelected={
                    selectedSource?.type === source.type &&
                    selectedSource.id === source.id
                  }
                  size="small"
                  name={tc(name)}
                  icon={{
                    name: CARD_INFO[type].icon,
                    size: 16,
                  }}
                  onSelect={() => onSelect(source)}
                  rightIcon={getVisibleStatusIcon(
                    moderated_status ?? undefined,
                    { isSyncedContentOfficial },
                  )}
                />
              );
            })}
            {filteredList.length === 0 ? emptyState : null}
          </Fragment>
          {isVirtualCollection && emptyState}
        </LoadingAndErrorWrapper>
      </SelectList>
    </Box>
  );
};
