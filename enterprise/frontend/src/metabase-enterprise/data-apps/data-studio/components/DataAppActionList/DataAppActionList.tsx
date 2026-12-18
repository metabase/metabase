import { useMemo } from "react";
import { t } from "ttag";

import { useListCollectionItemsQuery } from "metabase/api";
import { Alert, Icon } from "metabase/ui";
import {
  useListHttpActionsQuery,
  useListHttpServicesQuery,
} from "metabase-enterprise/api";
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
  const httpActionsQuery = useListHttpActionsQuery();
  const servicesQuery = useListHttpServicesQuery();

  const rows = useMemo(
    () =>
      getRows({
        app,
        collectionActions: collectionActionsQuery.data?.data ?? [],
        httpActions: httpActionsQuery.data,
        services: servicesQuery.data,
      }),
    [
      app,
      collectionActionsQuery.data,
      httpActionsQuery.data,
      servicesQuery.data,
    ],
  );
  const columns = useMemo(getColumns, []);

  const isLoading =
    collectionActionsQuery.isLoading ||
    httpActionsQuery.isLoading ||
    servicesQuery.isLoading;

  return (
    <HttpListTable
      rows={rows}
      columns={columns}
      isLoading={isLoading}
      error={collectionActionsQuery.error}
      emptyMessage={t`No actions yet`}
      notFoundMessage={t`Nothing found`}
      skeletonColumnWidths={[0.4, 0.35, 0.25]}
      banner={
        httpActionsQuery.isError && (
          <Alert color="error" icon={<Icon name="warning" />} flex="none">
            {t`The HTTP actions couldn't be loaded, so their services and statuses aren't shown.`}
          </Alert>
        )
      }
      getRowUrl={(row) => row.url}
    />
  );
}
