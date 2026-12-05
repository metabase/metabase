import { match } from "ts-pattern";
import { c, msgid, ngettext, t } from "ttag";

import {
  Badge,
  Ellipsified,
  FixedSizeIcon,
  Group,
  Menu,
  type TreeNodeData,
  type TreeTableColumnDef,
} from "metabase/ui";
import type {
  ActionProvider,
  HttpAction,
  HttpActionStatus,
} from "metabase-types/api";

import type { HttpActionUsages } from "../../hooks/use-http-action-usages";
import { findProviderTemplate, getUrlTemplateHost } from "../../utils";
import {
  type HttpActionArchiveChange,
  getHttpActionChangeLabel,
} from "../HttpActionArchiveModal";
import { getRowMenuColumn } from "../HttpListTable";

import { HttpActionStatusBadge } from "./HttpActionStatusBadge";
import type { HttpActionRow } from "./types";

export function getRows(
  actions: HttpAction[],
  providers: ActionProvider[],
  usages: HttpActionUsages,
): HttpActionRow[] {
  return actions.map((action) => ({
    id: action.id,
    name: action.name,
    ...getTypeAndRequestLabels(action, providers),
    action,
    apps: usages.get(action.entity_id) ?? [],
  }));
}

export function getTypeAndRequestLabels(
  action: HttpAction,
  providers: ActionProvider[],
): Pick<HttpActionRow, "typeLabel" | "requestLabel"> {
  return match(action)
    .with({ type: "http_action" }, ({ http_action: { request } }) => ({
      typeLabel: t`HTTP request`,
      requestLabel: `${request.method} ${getUrlTemplateHost(request.url)}`,
    }))
    .with({ type: "http_action_provider" }, ({ http_action_provider }) => {
      const templateRef = http_action_provider.template;
      const found = findProviderTemplate(providers, templateRef);
      if (found === undefined) {
        return { typeLabel: templateRef, requestLabel: templateRef };
      }
      const { provider, template } = found;
      // The list doesn't resolve a template's request, so its name stands in for it.
      return {
        typeLabel: c(
          "{0} is a service such as GitHub, {1} the name of one of its HTTP request templates",
        ).t`${provider.name}: ${template.name}`,
        requestLabel: template.name,
      };
    })
    .exhaustive();
}

export function getNameColumn<
  TData extends TreeNodeData & { name: string },
>(): TreeTableColumnDef<TData> {
  return {
    id: "name",
    accessorKey: "name",
    header: t`Name`,
    minWidth: 160,
    cell: ({ row }) => <Ellipsified>{row.original.name}</Ellipsified>,
  };
}

export function getStatusColumn<TData extends TreeNodeData>(
  getStatus: (row: TData) => HttpActionStatus | undefined,
): TreeTableColumnDef<TData> {
  return {
    id: "status",
    header: t`Status`,
    minWidth: 120,
    cell: ({ row }) => {
      const status = getStatus(row.original);
      return status === undefined ? null : (
        <HttpActionStatusBadge status={status} />
      );
    },
  };
}

type GetColumnsOpts = {
  /** What each row's menu offers; nothing leaves the menu out. */
  changes: readonly HttpActionArchiveChange[];
  onChange: (row: HttpActionRow, change: HttpActionArchiveChange) => void;
};

export function getColumns({
  changes,
  onChange,
}: GetColumnsOpts): TreeTableColumnDef<HttpActionRow>[] {
  const columns: TreeTableColumnDef<HttpActionRow>[] = [
    getNameColumn(),
    {
      id: "type",
      accessorKey: "typeLabel",
      header: t`Type`,
      minWidth: 160,
      cell: ({ row }) => (
        <Group gap="sm" wrap="nowrap">
          {row.original.action.type === "http_action_provider" && (
            <Badge variant="outline" flex="none">{t`Template`}</Badge>
          )}
          <Ellipsified>{row.original.typeLabel}</Ellipsified>
        </Group>
      ),
    },
    {
      id: "request",
      accessorKey: "requestLabel",
      header: t`Request`,
      minWidth: 200,
      cell: ({ row }) => <Ellipsified>{row.original.requestLabel}</Ellipsified>,
    },
    {
      id: "used-by",
      accessorFn: (row) => row.apps.length,
      header: t`Used by`,
      minWidth: 100,
      cell: ({ row }) => {
        const count = row.original.apps.length;
        return ngettext(msgid`${count} app`, `${count} apps`, count);
      },
    },
    getStatusColumn((row) => row.action.status),
  ];

  if (changes.length === 0) {
    return columns;
  }
  return [
    ...columns,
    getRowMenuColumn((row) =>
      changes.map((change) => {
        const { icon, label } = getHttpActionChangeLabel(change);
        return (
          <Menu.Item
            key={change}
            leftSection={<FixedSizeIcon name={icon} />}
            onClick={() => onChange(row, change)}
          >
            {label}
          </Menu.Item>
        );
      }),
    ),
  ];
}
