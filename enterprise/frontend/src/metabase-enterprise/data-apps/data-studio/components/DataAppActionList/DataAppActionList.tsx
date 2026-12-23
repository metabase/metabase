import { useMemo } from "react";
import { t } from "ttag";

import {
  useListCollectionItemsQuery,
  useListDataActionsQuery,
} from "metabase/api";
import { useListHttpServicesQuery } from "metabase-enterprise/api";
import { HttpListTable } from "metabase-enterprise/http-actions/components/HttpListTable";
import type { DataApp } from "metabase-types/api";

import { getColumns, getRows } from "./utils";

type DataAppActionListProps = {
  app: DataApp;
};

/**
 * The actions in the app's collection, each opening its page under the app, and the shared actions it lists, data and
 * HTTP actions, each opening its page under Data actions.
 */
export function DataAppActionList({ app }: DataAppActionListProps) {
  const collectionActionsQuery = useListCollectionItemsQuery({
    id: app.resource_collection_id,
    models: ["action"],
  });
  const actionsQuery = useListDataActionsQuery({});
  const servicesQuery = useListHttpServicesQuery();

  const rows = useMemo(
    () =>
      getRows({
        app,
        collectionActions: collectionActionsQuery.data?.data ?? [],
        actions: actionsQuery.data ?? [],
        services: servicesQuery.data ?? [],
      }),
    [app, collectionActionsQuery.data, actionsQuery.data, servicesQuery.data],
  );
  const columns = useMemo(getColumns, []);

  const isLoading =
    collectionActionsQuery.isLoading ||
    actionsQuery.isLoading ||
    servicesQuery.isLoading;

  return (
    <HttpListTable
      rows={rows}
      columns={columns}
      isLoading={isLoading}
      error={
        collectionActionsQuery.error ??
        actionsQuery.error ??
        servicesQuery.error
      }
      emptyMessage={t`No actions yet`}
      notFoundMessage={t`Nothing found`}
      getRowUrl={(row) => row.url}
    />
  );
}
