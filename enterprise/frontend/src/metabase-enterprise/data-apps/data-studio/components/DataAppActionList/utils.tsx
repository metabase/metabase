import { t } from "ttag";

import {
  Ellipsified,
  EntityNameCell,
  type TreeTableColumnDef,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { HttpActionStatusBadge } from "metabase-enterprise/http-actions/components/HttpActionStatusBadge";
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
  /** The HTTP actions, which give an HTTP action's row its service and status; undefined when they can't be read. */
  httpActions: HttpAction[] | undefined;
  /** Undefined when they can't be read. */
  services: HttpService[] | undefined;
};

export function getRows({
  app,
  collectionActions,
  httpActions,
  services,
}: GetRowsOpts): DataAppActionRow[] {
  const httpActionsById = new Map(
    (httpActions ?? []).map((action) => [action.id, action]),
  );

  return collectionActions.map((item): DataAppActionRow => {
    const row = {
      id: item.id,
      name: item.name,
      url: Urls.dataStudioDataAppAction(app.slug, item.id),
    };
    const httpAction = httpActionsById.get(item.id);
    if (httpAction !== undefined) {
      return {
        ...row,
        icon: HTTP_ACTION_ICON_NAME,
        typeLabel: getHttpActionServiceLabel(httpAction, services),
        status: httpAction.status,
      };
    }
    // without the HTTP actions, a row can't tell an HTTP action from a data action
    return {
      ...row,
      icon: "bolt",
      typeLabel: httpActions === undefined ? t`Action` : t`Data action`,
    };
  });
}

function getHttpActionServiceLabel(
  action: Pick<HttpAction, "http_action">,
  services: HttpService[] | undefined,
): string {
  if (services === undefined) {
    return t`Unknown service`;
  }
  const service = services.find(
    (other) => other.entity_id === action.http_action.service,
  );
  return service?.name ?? t`Missing service`;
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
