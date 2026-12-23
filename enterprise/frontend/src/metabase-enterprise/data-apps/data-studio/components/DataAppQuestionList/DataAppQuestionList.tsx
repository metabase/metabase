import { useMemo } from "react";
import { t } from "ttag";

import { useListCollectionItemsQuery } from "metabase/api";
import { Ellipsified, type TreeTableColumnDef } from "metabase/ui";
import * as Urls from "metabase/urls";
import { HttpListTable } from "metabase-enterprise/http-actions/components/HttpListTable";
import type { CollectionItem, DataApp } from "metabase-types/api";

type DataAppQuestionListProps = {
  app: DataApp;
};

/** The questions in the app's collection, each opening its page under the app. */
export function DataAppQuestionList({ app }: DataAppQuestionListProps) {
  const { data, isLoading, error } = useListCollectionItemsQuery({
    id: app.resource_collection_id,
    models: ["card"],
  });
  const items = useMemo(() => data?.data ?? [], [data]);
  const columns = useMemo(getColumns, []);

  return (
    <HttpListTable
      rows={items}
      columns={columns}
      isLoading={isLoading}
      error={error}
      emptyMessage={t`No questions yet`}
      notFoundMessage={t`Nothing found`}
      getRowUrl={(item) => Urls.dataStudioDataAppQuestion(app.slug, item.id)}
    />
  );
}

function getColumns(): TreeTableColumnDef<CollectionItem>[] {
  return [
    {
      id: "name",
      accessorKey: "name",
      header: t`Name`,
      minWidth: 160,
      cell: ({ row }) => <Ellipsified>{row.original.name}</Ellipsified>,
    },
  ];
}
