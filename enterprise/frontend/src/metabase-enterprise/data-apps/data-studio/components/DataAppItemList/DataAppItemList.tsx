import { useMemo } from "react";
import { t } from "ttag";

import { useListCollectionItemsQuery } from "metabase/api";
import { getNameColumn } from "metabase-enterprise/http-actions/components/HttpActionTable";
import { HttpListTable } from "metabase-enterprise/http-actions/components/HttpListTable";
import type { CollectionItem, DataApp } from "metabase-types/api";

type DataAppItemListProps = {
  app: DataApp;
  emptyMessage: string;
  getItemUrl: (itemId: number) => string;
};

export function DataAppItemList({
  app,
  emptyMessage,
  getItemUrl,
}: DataAppItemListProps) {
  const { data, isLoading, error } = useListCollectionItemsQuery({
    id: app.resource_collection_id,
    models: ["card"],
  });
  const items = useMemo(() => data?.data ?? [], [data]);
  const columns = useMemo(() => [getNameColumn<CollectionItem>()], []);

  return (
    <HttpListTable
      rows={items}
      columns={columns}
      isLoading={isLoading}
      error={error}
      emptyMessage={emptyMessage}
      notFoundMessage={t`Nothing found`}
      getRowUrl={(item) => getItemUrl(item.id)}
    />
  );
}
