import { useDisclosure, useElementSize } from "@mantine/hooks";
import type {
  CellContext,
  OnChangeFn,
  RowSelectionState,
} from "@tanstack/react-table";
import {
  type KeyboardEvent,
  type ReactNode,
  useMemo,
  useRef,
  useState,
} from "react";
import { t } from "ttag";

import {
  BaseCell,
  type ColumnOptions,
  DataGrid,
  type DataGridStylesProps,
  HeaderCellWrapper,
  useDataGridInstance,
} from "metabase/data-grid";
import {
  Box,
  Card,
  Checkbox,
  Flex,
  Text,
  TextInput,
  UnstyledButton,
} from "metabase/ui";
import type { DataTestColumn, DataTestRowValue } from "metabase-types/api";

import type { TestFixtureDraft } from "../../test-fixtures";
import { formatValue } from "../../utils";

import { TestFixtureColumnLabel } from "./TestFixtureColumnLabel";
import { TestFixtureColumnMenu } from "./TestFixtureColumnMenu";
import S from "./TestFixtureGrid.module.css";

type TestFixtureCells = TestFixtureDraft["rows"][number];

export type TestFixtureGridEditing = {
  onCellChange: (rowIndex: number, columnIndex: number, text: string) => void;
  onColumnChange: (columnIndex: number, column: DataTestColumn) => void;
  onColumnRemove: (columnIndex: number) => void;
};

type TestFixtureGridProps = {
  columns: DataTestColumn[];
  rows: TestFixtureCells[];
  editing?: TestFixtureGridEditing;
  footer?: ReactNode;
  rowSelection?: RowSelectionState;
  onRowSelectionChange?: OnChangeFn<RowSelectionState>;
};

const GRID_HEADER_HEIGHT = 56;
const GRID_ROW_HEIGHT = 36;
const GRID_MAX_HEIGHT = 558;
const ROW_SELECT_COLUMN_ID = "row-select";
const ROW_SELECT_COLUMN_WIDTH = 48;
const EDITING_COLUMN_SIZING = {
  [ROW_SELECT_COLUMN_ID]: ROW_SELECT_COLUMN_WIDTH,
};
const GRID_STYLES = {
  headerContainer: { height: GRID_HEADER_HEIGHT, flexShrink: 0 },
  headerCell: { height: GRID_HEADER_HEIGHT },
} satisfies DataGridStylesProps["styles"];

export function TestFixtureGrid({
  columns,
  rows,
  editing,
  footer,
  rowSelection,
  onRowSelectionChange,
}: TestFixtureGridProps) {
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
          cell:
            editing === undefined
              ? undefined
              : (props: CellContext<TestFixtureCells, DataTestRowValue>) => (
                  <EditableCell
                    label={t`Row ${props.row.index + 1}, ${column.name}`}
                    value={props.getValue()}
                    onCommit={(text) =>
                      editing.onCellChange(props.row.index, index, text)
                    }
                  />
                ),
        }),
      ),
    [columns, editing],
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
    GRID_HEADER_HEIGHT + Math.max(rows.length, 1) * GRID_ROW_HEIGHT,
    GRID_MAX_HEIGHT,
  );

  return (
    <Card withBorder p={0}>
      <Box ref={ref} h={height}>
        <DataGrid
          {...instance}
          styles={GRID_STYLES}
          isColumnReorderingDisabled
          classNames={editing ? { row: S.editableRow } : undefined}
          emptyState={
            <Text c="text-secondary" px="md" lh={`${GRID_ROW_HEIGHT}px`}>
              {t`This fixture has no rows.`}
            </Text>
          }
        />
      </Box>
      {footer}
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
        disabled={table.getRowCount() === 0}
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

function EditableCell({ label, value, onCommit }: EditableCellProps) {
  const [isEditing, { open, close }] = useDisclosure();
  const [returnFocus, setReturnFocus] = useState(false);
  if (isEditing) {
    return (
      <TestFixtureCellInput
        label={label}
        value={value}
        onCommit={onCommit}
        onClose={(restoreFocus) => {
          setReturnFocus(restoreFocus);
          close();
        }}
      />
    );
  }
  const displayValue = formatValue(value);
  return (
    <UnstyledButton
      className={S.cellButton}
      display="block"
      w="100%"
      h="100%"
      px={12}
      ta="start"
      fz="inherit"
      aria-label={t`${label}, ${displayValue}`}
      autoFocus={returnFocus}
      onFocus={(event) => {
        if (
          event.relatedTarget instanceof HTMLInputElement &&
          event.relatedTarget.hasAttribute("data-fixture-cell")
        ) {
          open();
        }
      }}
      onClick={open}
    >
      <TestFixtureCellValue value={value} />
    </UnstyledButton>
  );
}

type EditableCellProps = {
  label: string;
  value: DataTestRowValue;
  onCommit: (text: string) => void;
};

type TestFixtureCellInputProps = EditableCellProps & {
  onClose: (restoreFocus: boolean) => void;
};

function TestFixtureCellInput({
  label,
  value,
  onCommit,
  onClose,
}: TestFixtureCellInputProps) {
  const [initialText] = useState(value === null ? "" : String(value));
  const [text, setText] = useState(initialText);
  const isDoneRef = useRef(false);

  const finish = (reason: "Enter" | "Escape" | "blur") => {
    if (isDoneRef.current) {
      return;
    }
    isDoneRef.current = true;
    if (reason !== "Escape" && text !== initialText) {
      onCommit(text);
    }
    onClose(reason !== "blur");
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (
      !event.nativeEvent.isComposing &&
      (event.key === "Enter" || event.key === "Escape")
    ) {
      event.preventDefault();
      finish(event.key);
    }
  };

  return (
    <TextInput
      data-fixture-cell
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
      onBlur={() => finish("blur")}
    />
  );
}
