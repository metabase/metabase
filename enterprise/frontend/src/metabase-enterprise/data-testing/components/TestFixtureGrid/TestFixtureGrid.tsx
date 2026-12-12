import { useElementSize } from "@mantine/hooks";
import type {
  CellContext,
  OnChangeFn,
  RowSelectionState,
} from "@tanstack/react-table";
import { type KeyboardEvent, useMemo, useRef, useState } from "react";
import { t } from "ttag";

import {
  BaseCell,
  type ColumnOptions,
  DataGrid,
  HeaderCellWrapper,
  useDataGridInstance,
} from "metabase/data-grid";
import { Card, Checkbox, Flex, Text, TextInput } from "metabase/ui";
import type { DataTestColumn, DataTestRowValue } from "metabase-types/api";

import { formatValue } from "../../utils";

import { TestFixtureColumnLabel } from "./TestFixtureColumnLabel";
import { TestFixtureColumnMenu } from "./TestFixtureColumnMenu";
import S from "./TestFixtureGrid.module.css";

type TestFixtureCells = DataTestRowValue[];

export type TestFixtureGridEditing = {
  onCellChange: (rowIndex: number, columnIndex: number, text: string) => void;
  onColumnChange: (columnIndex: number, column: DataTestColumn) => void;
  onColumnRemove: (columnIndex: number) => void;
  onColumnAdd: () => void;
};

type TestFixtureGridProps = {
  columns: DataTestColumn[];
  rows: TestFixtureCells[];
  editing?: TestFixtureGridEditing;
  rowSelection?: RowSelectionState;
  onRowSelectionChange?: OnChangeFn<RowSelectionState>;
};

type EditingCell = {
  rowIndex: number;
  columnId: string;
};

const GRID_HEADER_HEIGHT = 56;
const GRID_ROW_HEIGHT = 36;
const GRID_MAX_HEIGHT = 560;
const ROW_SELECT_COLUMN_ID = "row-select";
const ROW_SELECT_COLUMN_WIDTH = 48;
const EDITING_COLUMN_SIZING = {
  [ROW_SELECT_COLUMN_ID]: ROW_SELECT_COLUMN_WIDTH,
};
const GRID_STYLES = {
  headerContainer: { height: GRID_HEADER_HEIGHT, flexShrink: 0 },
  headerCell: { height: GRID_HEADER_HEIGHT },
};

export function TestFixtureGrid({
  columns,
  rows,
  editing,
  rowSelection,
  onRowSelectionChange,
}: TestFixtureGridProps) {
  const [editingCell, setEditingCell] = useState<EditingCell | null>(null);
  const { ref, width } = useElementSize();

  const columnsOptions = useMemo(
    () =>
      columns.map(
        (column, index): ColumnOptions<TestFixtureCells, DataTestRowValue> => ({
          id: String(index),
          name: column.name,
          accessorFn: (cells) => cells[index] ?? null,
          formatter: (value) => <TestFixtureCellValue value={value} />,
          header: () =>
            editing ? (
              <TestFixtureColumnMenu
                column={column}
                otherNames={columns
                  .filter((_, otherIndex) => otherIndex !== index)
                  .map(({ name }) => name)}
                isRemovable={columns.length > 1}
                onChange={(newColumn) =>
                  editing.onColumnChange(index, newColumn)
                }
                onRemove={() => editing.onColumnRemove(index)}
              />
            ) : (
              <HeaderCellWrapper>
                <TestFixtureColumnLabel column={column} />
              </HeaderCellWrapper>
            ),
          getIsEditing: (columnId, rowIndex) =>
            editingCell?.columnId === columnId &&
            editingCell.rowIndex === rowIndex,
          editingCell: (
            props: CellContext<TestFixtureCells, DataTestRowValue>,
          ) => (
            <TestFixtureCellInput
              label={t`Row ${props.row.index + 1}, ${column.name}`}
              value={props.getValue()}
              onCommit={(text) => {
                editing?.onCellChange(props.row.index, index, text);
                setEditingCell(null);
              }}
              onCancel={() => setEditingCell(null)}
            />
          ),
        }),
      ),
    [columns, editing, editingCell],
  );

  const columnOrder = useMemo(
    () => columnsOptions.map(({ id }) => id),
    [columnsOptions],
  );

  const instance = useDataGridInstance({
    data: rows,
    columnsOptions,
    columnOrder,
    columnSizingMap: editing ? EDITING_COLUMN_SIZING : undefined,
    minGridWidth: width,
    enableRowSelection: editing !== undefined,
    rowSelection,
    onRowSelectionChange,
    columnRowSelectOptions: editing ? ROW_SELECT_COLUMN : undefined,
  });

  const height = Math.min(
    GRID_HEADER_HEIGHT + Math.max(rows.length, 1) * GRID_ROW_HEIGHT + 2,
    GRID_MAX_HEIGHT,
  );

  const handleBodyCellClick = (
    _event: React.MouseEvent<HTMLDivElement>,
    rowIndex: number,
    columnId: string,
  ) => {
    if (editing && columnId !== ROW_SELECT_COLUMN_ID) {
      setEditingCell({ rowIndex, columnId });
    }
  };

  return (
    <Card ref={ref} withBorder p={0} h={height}>
      <DataGrid
        {...instance}
        styles={GRID_STYLES}
        isColumnReorderingDisabled
        onBodyCellClick={editing ? handleBodyCellClick : undefined}
        onAddColumnClick={editing?.onColumnAdd}
        emptyState={
          <Text c="text-secondary" px="md" py="sm">
            {t`This fixture has no rows.`}
          </Text>
        }
      />
    </Card>
  );
}

const ROW_SELECT_COLUMN: ColumnOptions<TestFixtureCells, DataTestRowValue> = {
  id: ROW_SELECT_COLUMN_ID,
  name: "",
  accessorFn: () => null,
  header: ({ table }) => (
    <HeaderCellWrapper>
      <Checkbox
        aria-label={t`Select all rows`}
        checked={table.getIsAllRowsSelected()}
        indeterminate={table.getIsSomeRowsSelected()}
        onChange={table.getToggleAllRowsSelectedHandler()}
      />
    </HeaderCellWrapper>
  ),
  cell: ({ row }) => (
    <BaseCell>
      <Flex h="100%" align="center">
        <Checkbox
          aria-label={t`Select row ${row.index + 1}`}
          checked={row.getIsSelected()}
          onChange={row.getToggleSelectedHandler()}
        />
      </Flex>
    </BaseCell>
  ),
};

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

type TestFixtureCellInputProps = {
  label: string;
  value: DataTestRowValue;
  onCommit: (text: string) => void;
  onCancel: () => void;
};

function TestFixtureCellInput({
  label,
  value,
  onCommit,
  onCancel,
}: TestFixtureCellInputProps) {
  const [initialText] = useState(value === null ? "" : String(value));
  const [text, setText] = useState(initialText);
  const isDoneRef = useRef(false);

  const finish = (action: () => void) => {
    if (!isDoneRef.current) {
      isDoneRef.current = true;
      action();
    }
  };

  const commit = () =>
    finish(text === initialText ? onCancel : () => onCommit(text));

  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key === "Enter") {
      commit();
    } else if (event.key === "Escape") {
      finish(onCancel);
    }
  };

  return (
    <TextInput
      aria-label={label}
      value={text}
      placeholder="null"
      autoFocus
      variant="unstyled"
      w="100%"
      h="100%"
      radius={0}
      classNames={{
        wrapper: S.cellInputWrapper,
        input: S.cellInput,
      }}
      onFocus={(event) => event.currentTarget.select()}
      onChange={(event) => setText(event.target.value)}
      onKeyDown={handleKeyDown}
      onBlur={commit}
    />
  );
}
