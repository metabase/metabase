import { match } from "ts-pattern";
import { t } from "ttag";

import {
  Ellipsified,
  FixedSizeIcon,
  Menu,
  type TreeTableColumnDef,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  HttpActionRowMenu,
  HttpActionStatusBadge,
  getTypeAndRequestLabels,
} from "metabase-enterprise/http-actions/components/HttpActionTable";
import type {
  ActionProvider,
  BaseEntityId,
  CollectionItem,
  DataApp,
  HttpAction,
} from "metabase-types/api";

import type { DataAppActionRow } from "./types";

const MENU_COLUMN_WIDTH = 48;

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
      kind: "collection-action",
      id: `collection-action:${item.id}`,
      name: item.name,
      typeLabel: t`Data action`,
      item,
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
        kind: "missing-action",
        id: `missing-action:${entityId}`,
        name: t`Missing action ${entityId}`,
        typeLabel: null,
        entityId,
      };
    }
    return {
      kind: "http-action",
      id: `http-action:${entityId}`,
      name: action.name,
      typeLabel: getTypeAndRequestLabels(action, providers).typeLabel,
      entityId,
      action,
    };
  });

  return [...collectionRows, ...allowedRows];
}

export function getRowUrl(
  app: DataApp,
  row: DataAppActionRow,
): string | undefined {
  return match(row)
    .with({ kind: "collection-action" }, ({ item }) =>
      Urls.dataStudioDataAppAction(app.slug, item.id),
    )
    .with({ kind: "http-action" }, ({ action }) =>
      Urls.dataStudioHttpAction(action.id),
    )
    .with({ kind: "missing-action" }, () => undefined)
    .exhaustive();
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
    {
      id: "name",
      accessorKey: "name",
      header: t`Name`,
      minWidth: 200,
      cell: ({ row }) => <Ellipsified>{row.original.name}</Ellipsified>,
    },
    {
      id: "type",
      accessorKey: "typeLabel",
      header: t`Type`,
      minWidth: 160,
      cell: ({ row }) => (
        <Ellipsified>{row.original.typeLabel ?? "-"}</Ellipsified>
      ),
    },
    {
      id: "status",
      header: t`Status`,
      minWidth: 120,
      cell: ({ row }) => {
        const { original } = row;
        return original.kind === "http-action" &&
          original.action.status !== undefined ? (
          <HttpActionStatusBadge status={original.action.status} />
        ) : null;
      },
    },
  ];

  if (onRemove === undefined) {
    return columns;
  }
  return [
    ...columns,
    {
      id: "menu",
      header: "",
      width: MENU_COLUMN_WIDTH,
      cell: ({ row }) => {
        const { original } = row;
        return original.kind === "collection-action" ? null : (
          <HttpActionRowMenu name={original.name}>
            <Menu.Item
              leftSection={<FixedSizeIcon name="trash" />}
              disabled={isChangePending}
              onClick={() => onRemove(original.entityId)}
            >
              {t`Remove from allowed actions`}
            </Menu.Item>
          </HttpActionRowMenu>
        );
      },
    },
  ];
}
