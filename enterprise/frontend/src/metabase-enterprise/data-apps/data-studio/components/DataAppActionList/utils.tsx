import { t } from "ttag";

import {
  Badge,
  Ellipsified,
  EntityNameCell,
  Group,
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

/** A row of a data app's Actions tab: an action in the app's collection, or a shared one it lists. */
type DataAppActionRow = {
  id: number;
  name: string;
  icon: IconName;
  /** What the action is: a data action, or the service an HTTP action calls. */
  typeLabel: string;
  url: string;
  status?: HttpActionStatus;
  isShared: boolean;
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

  // an HTTP action belongs to no app, so the app's own actions are data actions
  const ownRows = collectionActions.map(
    (item): DataAppActionRow => ({
      id: item.id,
      name: item.name,
      url: Urls.dataStudioDataAppAction(app.slug, item.id),
      isShared: false,
      icon: "bolt",
      typeLabel: t`Data action`,
    }),
  );
  // a shared action opens under Data actions, where its own page is
  const sharedRows = (app.allowed_actions ?? [])
    .filter((action) => !action.archived)
    .map((action): DataAppActionRow => {
      const row = {
        id: action.id,
        name: action.name,
        url: Urls.dataStudioAction(action.id),
        isShared: true,
      };
      if (action.type !== "http_action") {
        return { ...row, icon: "bolt", typeLabel: t`Data action` };
      }
      const httpAction = httpActionsById.get(action.id);
      return {
        ...row,
        icon: HTTP_ACTION_ICON_NAME,
        typeLabel:
          httpAction === undefined
            ? t`Unknown service`
            : getHttpActionServiceLabel(httpAction, services),
        status: httpAction?.status,
      };
    });

  return [...ownRows, ...sharedRows];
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
        <Group gap="sm" wrap="nowrap" miw={0}>
          <EntityNameCell icon={row.original.icon} name={row.original.name} />
          {row.original.isShared && (
            <Badge variant="light" flex="none">{t`Shared`}</Badge>
          )}
        </Group>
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
