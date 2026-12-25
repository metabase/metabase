import { t } from "ttag";

import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import type { TreeTableColumnDef } from "metabase/ui";
import { Ellipsified, EntityNameCell } from "metabase/ui";
import { TOOLTIP_OPEN_DELAY_MS } from "metabase/utils/constants";
import type { WritebackAction } from "metabase-types/api";

export function getColumns(): TreeTableColumnDef<WritebackAction>[] {
  return [
    {
      id: "name",
      header: t`Name`,
      width: "auto",
      minWidth: 120,
      maxAutoWidth: 520,
      enableSorting: true,
      accessorFn: (action) => action.name,
      cell: ({ getValue }) => (
        <EntityNameCell icon="bolt" name={String(getValue())} />
      ),
    },
    {
      id: "model",
      header: t`Model`,
      width: "auto",
      minWidth: 100,
      maxAutoWidth: 520,
      enableSorting: true,
      accessorFn: (action) => action.model?.name ?? "",
      cell: ({ getValue }) => (
        <Ellipsified tooltipProps={{ openDelay: TOOLTIP_OPEN_DELAY_MS }}>
          {String(getValue())}
        </Ellipsified>
      ),
    },
    {
      id: "collection",
      header: t`Collection`,
      width: "auto",
      minWidth: 100,
      maxAutoWidth: 520,
      enableSorting: true,
      accessorFn: (action) => action.collection?.name ?? ROOT_COLLECTION.name,
      cell: ({ getValue }) => (
        <Ellipsified tooltipProps={{ openDelay: TOOLTIP_OPEN_DELAY_MS }}>
          {String(getValue())}
        </Ellipsified>
      ),
    },
  ];
}
