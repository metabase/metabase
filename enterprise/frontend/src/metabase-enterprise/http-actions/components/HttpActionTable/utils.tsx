import { t } from "ttag";

import {
  Ellipsified,
  type TreeNodeData,
  type TreeTableColumnDef,
} from "metabase/ui";
import type { HttpActionListItem, HttpService } from "metabase-types/api";

/** The name of the service `action` calls among `services`, or why there is none. */
export function getHttpActionServiceLabel(
  action: HttpActionListItem,
  services: HttpService[],
): string {
  const entityId = action.http_action?.service;
  const service = services.find((other) => other.entity_id === entityId);
  return service?.name ?? t`Missing service`;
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
