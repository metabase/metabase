import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import { Ellipsified, type TreeTableColumnDef } from "metabase/ui";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";

import { QualityCheckStatusBadge } from "../../components/QualityCheckStatusBadge";
import type { QualityCheck } from "../../types";
import {
  getCheckStatus,
  getCheckStatusLabel,
  getCheckTypeLabel,
  getLastRun,
} from "../../utils";

export function getQualityCheckColumns(): TreeTableColumnDef<QualityCheck>[] {
  return [
    {
      id: "name",
      header: t`Name`,
      minWidth: 240,
      accessorFn: (check) => check.name,
      cell: ({ row }) => <Ellipsified>{row.original.name}</Ellipsified>,
    },
    {
      id: "table",
      header: t`Table`,
      width: 180,
      accessorFn: (check) => check.table.display_name,
      cell: ({ row }) => (
        <Ellipsified>{row.original.table.display_name}</Ellipsified>
      ),
    },
    {
      id: "type",
      header: t`Type`,
      width: 160,
      accessorFn: (check) => getCheckTypeLabel(check.type),
    },
    {
      id: "owner",
      header: t`Owner`,
      width: 160,
      accessorFn: (check) => check.owner?.common_name ?? "",
      cell: ({ row }) =>
        row.original.owner ? (
          <Ellipsified>{row.original.owner.common_name}</Ellipsified>
        ) : (
          EMPTY_CELL_PLACEHOLDER
        ),
    },
    {
      id: "status",
      header: t`Last result`,
      width: 130,
      accessorFn: (check) => getCheckStatusLabel(getCheckStatus(check)),
      cell: ({ row }) => (
        <QualityCheckStatusBadge status={getCheckStatus(row.original)} />
      ),
    },
    {
      id: "last_run",
      header: t`Last run`,
      width: 190,
      sortDescFirst: true,
      accessorFn: (check) => getLastRun(check)?.started_at ?? "",
      cell: ({ row }) => {
        const lastRun = getLastRun(row.original);
        return lastRun ? (
          <DateTime value={lastRun.started_at} />
        ) : (
          EMPTY_CELL_PLACEHOLDER
        );
      },
    },
  ];
}
