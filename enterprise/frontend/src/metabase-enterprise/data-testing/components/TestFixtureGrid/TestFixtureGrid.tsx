import { useElementSize } from "@mantine/hooks";
import { useMemo } from "react";
import { t } from "ttag";

import {
  type ColumnOptions,
  DataGrid,
  HeaderCellWrapper,
  useDataGridInstance,
} from "metabase/data-grid";
import { Card, Stack, Text } from "metabase/ui";
import type { DataTestColumn, DataTestRowValue } from "metabase-types/api";

import { formatValue } from "../../utils";

type TestFixtureCells = DataTestRowValue[];

type TestFixtureGridProps = {
  columns: DataTestColumn[];
  rows: TestFixtureCells[];
};

const GRID_HEADER_HEIGHT = 56;
const GRID_ROW_HEIGHT = 36;
const GRID_MAX_HEIGHT = 560;
const GRID_STYLES = {
  headerContainer: { height: GRID_HEADER_HEIGHT, flexShrink: 0 },
  headerCell: { height: GRID_HEADER_HEIGHT },
};

export function TestFixtureGrid({ columns, rows }: TestFixtureGridProps) {
  const columnsOptions = useMemo(
    () =>
      columns.map(
        (column, index): ColumnOptions<TestFixtureCells, DataTestRowValue> => ({
          id: String(index),
          name: column.name,
          accessorFn: (cells) => cells[index] ?? null,
          formatter: (value) => <TestFixtureCellValue value={value} />,
          header: () => <TestFixtureColumnHeader column={column} />,
        }),
      ),
    [columns],
  );
  const { ref, width } = useElementSize();
  const instance = useDataGridInstance({
    data: rows,
    columnsOptions,
    minGridWidth: width,
  });
  const height = Math.min(
    GRID_HEADER_HEIGHT + Math.max(rows.length, 1) * GRID_ROW_HEIGHT + 2,
    GRID_MAX_HEIGHT,
  );

  return (
    <Card ref={ref} withBorder p={0} h={height}>
      <DataGrid
        {...instance}
        styles={GRID_STYLES}
        isColumnReorderingDisabled
        emptyState={
          <Text
            c="text-secondary"
            px="md"
            py="sm"
          >{t`This fixture has no rows.`}</Text>
        }
      />
    </Card>
  );
}

type TestFixtureColumnHeaderProps = {
  column: DataTestColumn;
};

function TestFixtureColumnHeader({ column }: TestFixtureColumnHeaderProps) {
  return (
    <HeaderCellWrapper>
      <Stack gap={0} miw={0}>
        <Text fw="bold" truncate>
          {column.name}
        </Text>
        <Text ff="monospace" fz="sm" c="text-secondary" truncate>
          {column.cast_type}
        </Text>
      </Stack>
    </HeaderCellWrapper>
  );
}

type TestFixtureCellValueProps = {
  value: DataTestRowValue;
};

function TestFixtureCellValue({ value }: TestFixtureCellValueProps) {
  return (
    <Text
      component="span"
      c={value === null ? "text-disabled" : "inherit"}
      fz="inherit"
      fw="inherit"
      lh="inherit"
    >
      {formatValue(value)}
    </Text>
  );
}
