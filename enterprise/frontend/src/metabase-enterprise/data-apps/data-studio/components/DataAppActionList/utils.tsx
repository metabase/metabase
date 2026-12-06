import { t } from "ttag";

import {
  Ellipsified,
  FixedSizeIcon,
  Menu,
  type TreeTableColumnDef,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  HttpActionStatusBadge,
  getNameColumn,
  getTypeAndRequestLabels,
} from "metabase-enterprise/http-actions/components/HttpActionTable";
import {
  getRowMenuColumn,
  getStatusColumn,
} from "metabase-enterprise/http-actions/components/HttpListTable";
import type {
  ActionProvider,
  BaseEntityId,
  CollectionItem,
  DataApp,
  HttpAction,
  HttpActionStatus,
} from "metabase-types/api";

/**
 * A row of a data app's Actions tab: an action in the app's collection, which the app may run without listing it, an
 * HTTP action on its allowed list, or an id on that list that names no live HTTP action.
 */
type DataAppActionRow = {
  id: string;
  name: string;
  /** `null` for an id that names no action. */
  typeLabel: string | null;
  /** The page the row opens, none for an id that names no action. */
  url?: string;
  status?: HttpActionStatus;
  /** The id on the allowed list, which the row's menu removes; none for an action in the collection. */
  entityId?: BaseEntityId;
};

type GetRowsOpts = {
  app: DataApp;
  collectionActions: CollectionItem[];
  /** `undefined` when the HTTP actions couldn't be read, which leaves the allowed ones out rather than missing. */
  httpActions: HttpAction[] | undefined;
  providers: ActionProvider[];
};

export function getRows({
  app,
  collectionActions,
  httpActions,
  providers,
}: GetRowsOpts): DataAppActionRow[] {
  const collectionRows = collectionActions.map(
    (item): DataAppActionRow => ({
      id: `collection-action:${item.id}`,
      name: item.name,
      typeLabel: t`Data action`,
      url: Urls.dataStudioDataAppAction(app.slug, item.id),
    }),
  );
  if (httpActions === undefined) {
    return collectionRows;
  }

  const missingIds = new Set(app.missing_actions);
  const httpActionsByEntityId = new Map(
    httpActions.map((action) => [action.entity_id, action]),
  );
  const allowedRows = app.allowed_actions.map((entityId): DataAppActionRow => {
    const action = httpActionsByEntityId.get(entityId);
    // The app's missing_actions decides, but while the action list, which refetches on its own, disagrees, an id it
    // lacks still gets a row, so that it can be removed.
    if (missingIds.has(entityId) || action === undefined) {
      return {
        id: `missing-action:${entityId}`,
        name: t`Missing action ${entityId}`,
        typeLabel: null,
        entityId,
      };
    }
    return {
      id: `http-action:${entityId}`,
      name: action.name,
      typeLabel: getTypeAndRequestLabels(action, providers).typeLabel,
      url: Urls.dataStudioHttpAction(action.id),
      status: action.status,
      entityId,
    };
  });

  return [...collectionRows, ...allowedRows];
}

type GetColumnsOpts = {
  /** Offered on the rows of the allowed list; without it the list can't be changed. */
  onRemove?: (entityId: BaseEntityId) => void;
  /** Whether the last change to the list is still being saved or read back, which the next one must wait for. */
  isChangePending: boolean;
};

export function getColumns({
  onRemove,
  isChangePending,
}: GetColumnsOpts): TreeTableColumnDef<DataAppActionRow>[] {
  const columns: TreeTableColumnDef<DataAppActionRow>[] = [
    getNameColumn(),
    {
      id: "type",
      accessorKey: "typeLabel",
      header: t`Type`,
      minWidth: 160,
      cell: ({ row }) => (
        <Ellipsified>{row.original.typeLabel ?? "-"}</Ellipsified>
      ),
    },
    getStatusColumn(({ status }) =>
      status === undefined ? null : <HttpActionStatusBadge status={status} />,
    ),
  ];

  if (onRemove === undefined) {
    return columns;
  }
  return [
    ...columns,
    getRowMenuColumn(({ entityId }) =>
      entityId === undefined ? undefined : (
        <Menu.Item
          leftSection={<FixedSizeIcon name="trash" />}
          disabled={isChangePending}
          onClick={() => onRemove(entityId)}
        >
          {t`Remove from allowed actions`}
        </Menu.Item>
      ),
    ),
  ];
}
