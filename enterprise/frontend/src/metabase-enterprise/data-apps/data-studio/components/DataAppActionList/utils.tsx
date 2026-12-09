import { t } from "ttag";

import {
  Ellipsified,
  EntityNameCell,
  type TreeTableColumnDef,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  HttpActionStatusBadge,
  getHttpActionServiceLabel,
} from "metabase-enterprise/http-actions/components/HttpActionTable";
import { getStatusColumn } from "metabase-enterprise/http-actions/components/HttpListTable";
import { HTTP_ACTION_ICON_NAME } from "metabase-enterprise/http-actions/utils";
import type {
  CollectionItem,
  DataApp,
  HttpAction,
  HttpActionStatus,
  HttpService,
} from "metabase-types/api";
import type { IconName } from "metabase-types/api/icon";

/** A row of a data app's Actions tab: an action in the app's collection. */
type DataAppActionRow = {
  id: number;
  name: string;
  icon: IconName;
  /** What the action is: a data action, or the service an HTTP action calls. */
  typeLabel: string;
  url: string;
  status?: HttpActionStatus;
};

type GetRowsOpts = {
  app: DataApp;
  collectionActions: CollectionItem[];
  /** The HTTP actions, which give an HTTP action's row its service and status; empty when they couldn't be read. */
  httpActions: HttpAction[];
  services: HttpService[];
};

export function getRows({
  app,
  collectionActions,
  httpActions,
  services,
}: GetRowsOpts): DataAppActionRow[] {
  const httpActionsById = new Map(
    httpActions.map((action) => [action.id, action]),
  );

  return collectionActions.map((item): DataAppActionRow => {
    const url = Urls.dataStudioDataAppAction(app.slug, item.id);
    const httpAction = httpActionsById.get(item.id);
    return httpAction === undefined
      ? {
          id: item.id,
          name: item.name,
          icon: "bolt",
          typeLabel: t`Data action`,
          url,
        }
      : {
          id: item.id,
          name: item.name,
          icon: HTTP_ACTION_ICON_NAME,
          typeLabel: getHttpActionServiceLabel(httpAction, services),
          url,
          status: httpAction.status,
        };
  });
}

export function getColumns(): TreeTableColumnDef<DataAppActionRow>[] {
  return [
    {
      id: "name",
      accessorKey: "name",
      header: t`Name`,
      minWidth: 160,
      cell: ({ row }) => (
        <EntityNameCell icon={row.original.icon} name={row.original.name} />
      ),
    },
    {
      id: "type",
      accessorKey: "typeLabel",
      header: t`Type`,
      minWidth: 160,
      cell: ({ row }) => <Ellipsified>{row.original.typeLabel}</Ellipsified>,
    },
    getStatusColumn(({ status }) =>
      status === undefined ? null : <HttpActionStatusBadge status={status} />,
    ),
  ];
}
