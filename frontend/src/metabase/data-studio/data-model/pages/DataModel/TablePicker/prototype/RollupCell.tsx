// PROTOTYPE: what a database or schema row shows in the columns that only tables have values for:
// a count or a verdict per column, with the breakdown on hover.
import { type ReactNode, createContext, useContext } from "react";
import { msgid, ngettext, t } from "ttag";

import { useNumberFormatter } from "metabase/common/hooks/use-number-formatter";
import { getDataLayerLabel } from "metabase/metadata/utils/data-layer";
import { Box, Flex, Group, Skeleton, Stack, Tooltip } from "metabase/ui";
import type { TableDataLayer } from "metabase-types/api";

import { DataLayerBadge } from "./DataLayerBadge";
import S from "./RollupCell.module.css";
import type { Rollup } from "./rollups";

export type RollupColumn = "owner" | "data-layer" | "rows" | "published";

export const RollupContext = createContext<Map<string, Rollup>>(new Map());

interface CellProps {
  rollup: Rollup;
}

const TOOLTIP_OPEN_DELAY = 300;
const MAX_TOOLTIP_OWNERS = 6;
const COMPACT_NUMBER = { compact: true };
const FULL_NUMBER = { maximumFractionDigits: 0 };

// Most visible first
const LAYERS: TableDataLayer[] = ["final", "internal", "hidden"];

function Placeholder({ children }: { children: ReactNode }) {
  return <Box c="text-disabled">{children}</Box>;
}

function BreakdownRow({ label, count }: { label: string; count: number }) {
  return (
    <Group justify="space-between" gap="lg" wrap="nowrap">
      <Box>{label}</Box>
      <Box className={S.numeric}>{count}</Box>
    </Group>
  );
}

function OwnerCell({ rollup }: CellProps) {
  const count = rollup.owners.length;
  if (count === 0) {
    return <Placeholder>{t`None`}</Placeholder>;
  }
  const shown = rollup.owners.slice(0, MAX_TOOLTIP_OWNERS);
  const moreCount = count - shown.length;

  return (
    <Tooltip
      openDelay={TOOLTIP_OPEN_DELAY}
      label={
        <Stack gap={2}>
          {shown.map((owner) => (
            <BreakdownRow
              key={owner.key}
              label={owner.name}
              count={owner.tableCount}
            />
          ))}
          {moreCount > 0 && <Box>{t`+${moreCount} more`}</Box>}
          {rollup.unownedCount > 0 && (
            <BreakdownRow label={t`None`} count={rollup.unownedCount} />
          )}
        </Stack>
      }
    >
      <Box className={S.truncate}>
        {ngettext(msgid`${count} owner`, `${count} owners`, count)}
      </Box>
    </Tooltip>
  );
}

function getUnanimousLayerLabel(layer: TableDataLayer): string {
  switch (layer) {
    case "hidden":
      return t`All hidden`;
    case "internal":
      return t`All internal`;
    case "final":
      return t`All final`;
  }
}

function LayerCell({ rollup }: CellProps) {
  const total = LAYERS.reduce((sum, layer) => sum + rollup.layers[layer], 0);
  if (total === 0) {
    return <Placeholder>—</Placeholder>;
  }
  const unanimousLayer = LAYERS.find((layer) => rollup.layers[layer] === total);
  if (unanimousLayer) {
    return (
      <DataLayerBadge layer={unanimousLayer}>
        {getUnanimousLayerLabel(unanimousLayer)}
      </DataLayerBadge>
    );
  }
  return (
    <Tooltip
      openDelay={TOOLTIP_OPEN_DELAY}
      label={
        <Stack gap={2}>
          {LAYERS.filter((layer) => rollup.layers[layer] > 0).map((layer) => (
            <BreakdownRow
              key={layer}
              label={getDataLayerLabel(layer)}
              count={rollup.layers[layer]}
            />
          ))}
        </Stack>
      }
    >
      <Box display="inline-flex">
        <DataLayerBadge>{t`Mixed`}</DataLayerBadge>
      </Box>
    </Tooltip>
  );
}

function RowsCell({ rollup }: CellProps) {
  const formatCompact = useNumberFormatter(COMPACT_NUMBER);
  const formatFull = useNumberFormatter(FULL_NUMBER);
  const { rowCount, rowCountTables, tableCount } = rollup;
  if (rowCount == null) {
    return <Placeholder>—</Placeholder>;
  }
  const formattedRowCount = formatFull(rowCount);

  return (
    <Tooltip
      openDelay={TOOLTIP_OPEN_DELAY}
      label={
        <Stack gap={2}>
          <Box>{t`${formattedRowCount} rows`}</Box>
          {rowCountTables < tableCount && (
            <Box>{t`Counted in ${rowCountTables} of ${tableCount} tables`}</Box>
          )}
        </Stack>
      }
    >
      <Box className={S.numeric}>{formatCompact(rowCount)}</Box>
    </Tooltip>
  );
}

function PublishedCell({ rollup }: CellProps) {
  const { publishedCount, tableCount } = rollup;
  return (
    <Box className={S.numeric}>{t`${publishedCount} of ${tableCount}`}</Box>
  );
}

const CELLS = {
  owner: OwnerCell,
  "data-layer": LayerCell,
  rows: RowsCell,
  published: PublishedCell,
};

interface RollupCellProps {
  column: RollupColumn;
  nodeKey: string;
}

export function RollupCell({ column, nodeKey }: RollupCellProps) {
  const rollup = useContext(RollupContext).get(nodeKey);
  const Cell = CELLS[column];

  return (
    <Flex
      w="100%"
      miw={0}
      align="center"
      // Numbers keep the right alignment their table rows use
      justify={column === "rows" ? "flex-end" : "flex-start"}
      data-testid={`rollup-${column}`}
    >
      {/* No rollup yet: the tables below this row are still loading */}
      {rollup == null && <Skeleton h={8} w={40} radius="xl" />}
      {rollup?.tableCount === 0 && <Placeholder>—</Placeholder>}
      {rollup != null && rollup.tableCount > 0 && <Cell rollup={rollup} />}
    </Flex>
  );
}
