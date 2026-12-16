import { match } from "ts-pattern";
import { c, t } from "ttag";

import { EmptyCell } from "metabase/common/data-studio/components/EmptyCell";
import { OwnerSummaryCell } from "metabase/common/data-studio/components/OwnerSummaryCell";
import { SummaryTooltip } from "metabase/common/data-studio/components/SummaryTooltip";
import { useNumberFormatter } from "metabase/common/hooks/use-number-formatter";
import {
  DATA_LAYERS,
  getDataLayerLabel,
} from "metabase/metadata/utils/data-layer";
import { Box, Flex, Skeleton } from "metabase/ui";
import type { TableDataLayer } from "metabase-types/api";

import { DataLayerLabel } from "../DataLayerLabel";
import type { RollupColumn, RollupState, TablesRollup } from "../types";

import S from "./RollupCell.module.css";

const COMPACT_NUMBER_OPTIONS = { compact: true };
const FULL_NUMBER_OPTIONS = { maximumFractionDigits: 0 };

interface RollupCellProps {
  column: RollupColumn;
  /** `undefined` for a row the rollups don't cover; renders nothing */
  state: RollupState | undefined;
}

/**
 * What a database or schema row shows in a column that only tables have
 * values for: a summary of the tables below the row.
 */
export function RollupCell({ column, state }: RollupCellProps) {
  return (
    <Flex
      w="100%"
      miw={0}
      align="center"
      justify={column === "rows" ? "flex-end" : "flex-start"}
      data-testid={`rollup-${column}`}
    >
      {match(state)
        .with(undefined, { status: "unavailable" }, () => null)
        .with({ status: "loading" }, () => (
          <Skeleton h={8} w={40} radius="xl" />
        ))
        .with({ status: "loaded" }, ({ rollup }) =>
          rollup.tableCount === 0 ? (
            <EmptyCell />
          ) : (
            <RollupValue column={column} rollup={rollup} />
          ),
        )
        .exhaustive()}
    </Flex>
  );
}

function RollupValue({
  column,
  rollup,
}: {
  column: RollupColumn;
  rollup: TablesRollup;
}) {
  return match(column)
    .with("owner", () => <OwnerSummaryCell {...rollup.ownerCounts} />)
    .with("data-layer", () => <DataLayerValue rollup={rollup} />)
    .with("rows", () => <RowCountValue rollup={rollup} />)
    .with("published", () => <PublishedValue rollup={rollup} />)
    .exhaustive();
}

function getAllInLayerLabel(layer: TableDataLayer): string {
  return match(layer)
    .with("hidden", () => t`All hidden`)
    .with("internal", () => t`All internal`)
    .with("final", () => t`All final`)
    .exhaustive();
}

function DataLayerValue({ rollup }: { rollup: TablesRollup }) {
  const { layerCounts, tableCount } = rollup;
  const sharedLayer = DATA_LAYERS.find(
    (layer) => layerCounts[layer] === tableCount,
  );
  if (sharedLayer) {
    return (
      <DataLayerLabel layer={sharedLayer}>
        {getAllInLayerLabel(sharedLayer)}
      </DataLayerLabel>
    );
  }

  const layers = DATA_LAYERS.filter((layer) => layerCounts[layer] > 0);
  if (layers.length === 0) {
    return <EmptyCell />;
  }
  return (
    <SummaryTooltip
      rows={layers.map((layer) => ({
        key: layer,
        label: getDataLayerLabel(layer),
        value: layerCounts[layer],
      }))}
    >
      <Box display="inline-flex">
        <DataLayerLabel>{t`Mixed`}</DataLayerLabel>
      </Box>
    </SummaryTooltip>
  );
}

function RowCountValue({ rollup }: { rollup: TablesRollup }) {
  const formatCompact = useNumberFormatter(COMPACT_NUMBER_OPTIONS);
  const formatFull = useNumberFormatter(FULL_NUMBER_OPTIONS);
  const { rowCount, rowCountTableCount, tableCount } = rollup;
  if (rowCount == null) {
    return <EmptyCell />;
  }

  return (
    <SummaryTooltip
      rows={[
        {
          key: "rows",
          label: t`Total rows`,
          value: formatFull(rowCount),
        },
        {
          key: "counted",
          label: t`Tables with a row count`,
          value: c("{0} tables out of {1} tables")
            .t`${rowCountTableCount} of ${tableCount}`,
        },
      ]}
    >
      <Box className={S.number}>{formatCompact(rowCount)}</Box>
    </SummaryTooltip>
  );
}

function PublishedValue({ rollup }: { rollup: TablesRollup }) {
  const { publishedCount, tableCount } = rollup;
  return (
    <Box className={S.number}>
      {c("{0} published tables out of {1} tables")
        .t`${publishedCount} of ${tableCount}`}
    </Box>
  );
}
