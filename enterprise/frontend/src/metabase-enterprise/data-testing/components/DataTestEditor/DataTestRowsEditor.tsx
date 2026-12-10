import { t } from "ttag";

import {
  ActionIcon,
  Autocomplete,
  Box,
  Button,
  Group,
  Icon,
  ScrollArea,
  Text,
  TextInput,
  Tooltip,
} from "metabase/ui";
import type { DataTestColumn, DataTestRowValue } from "metabase-types/api";

import S from "./DataTestRowsEditor.module.css";
import {
  CAST_TYPE_SUGGESTIONS,
  type DataTestRowsDraft,
  addRowsColumn,
  addRowsRow,
  getCellText,
  removeRowsColumn,
  removeRowsRow,
  setRowsCell,
  setRowsColumn,
} from "./drafts";

type DataTestRowsEditorProps = {
  label: string;
  rows: DataTestRowsDraft;
  onChange: (rows: DataTestRowsDraft) => void;
};

export function DataTestRowsEditor({
  label,
  rows,
  onChange,
}: DataTestRowsEditorProps) {
  return (
    <Box>
      <ScrollArea type="auto">
        <Box component="table" className={S.table} aria-label={label}>
          <thead>
            <tr>
              {rows.columns.map((column, columnIndex) => (
                <ColumnHeader
                  key={columnIndex}
                  column={column}
                  columnIndex={columnIndex}
                  isRemovable={rows.columns.length > 1}
                  onChange={(newColumn) =>
                    onChange(setRowsColumn(rows, columnIndex, newColumn))
                  }
                  onRemove={() => onChange(removeRowsColumn(rows, columnIndex))}
                />
              ))}
              <Box component="th" className={S.actionCell}>
                <Tooltip label={t`Add column`}>
                  <ActionIcon
                    aria-label={t`Add column`}
                    onClick={() => onChange(addRowsColumn(rows))}
                  >
                    <Icon name="add" />
                  </ActionIcon>
                </Tooltip>
              </Box>
            </tr>
          </thead>
          <tbody>
            {rows.rows.map((cells, rowIndex) => (
              <tr key={rowIndex}>
                {rows.columns.map((column, columnIndex) => (
                  <Box component="td" key={columnIndex}>
                    <CellInput
                      label={t`Row ${rowIndex + 1}, ${column.name}`}
                      value={cells[columnIndex] ?? null}
                      onChange={(text) =>
                        onChange(setRowsCell(rows, rowIndex, columnIndex, text))
                      }
                    />
                  </Box>
                ))}
                <Box component="td" className={S.actionCell}>
                  <ActionIcon
                    aria-label={t`Remove row ${rowIndex + 1}`}
                    onClick={() => onChange(removeRowsRow(rows, rowIndex))}
                  >
                    <Icon name="close" />
                  </ActionIcon>
                </Box>
              </tr>
            ))}
          </tbody>
        </Box>
      </ScrollArea>
      {rows.rows.length === 0 && (
        <Text c="text-secondary" px="md" py="sm">
          {t`No rows yet.`}
        </Text>
      )}
      <Group px="md" py="sm">
        <Button
          size="sm"
          leftSection={<Icon name="add" />}
          onClick={() => onChange(addRowsRow(rows))}
        >
          {t`Add row`}
        </Button>
      </Group>
    </Box>
  );
}

type ColumnHeaderProps = {
  column: DataTestColumn;
  columnIndex: number;
  isRemovable: boolean;
  onChange: (column: DataTestColumn) => void;
  onRemove: () => void;
};

function ColumnHeader({
  column,
  columnIndex,
  isRemovable,
  onChange,
  onRemove,
}: ColumnHeaderProps) {
  const columnNumber = columnIndex + 1;

  return (
    <Box component="th" className={S.columnCell}>
      <Group gap="xs" wrap="nowrap">
        <TextInput
          aria-label={t`Column ${columnNumber} name`}
          placeholder={t`Column`}
          size="sm"
          flex={1}
          fw="bold"
          value={column.name}
          onChange={(event) =>
            onChange({ ...column, name: event.target.value })
          }
        />
        {isRemovable && (
          <ActionIcon
            aria-label={t`Remove column ${columnNumber}`}
            size="sm"
            onClick={onRemove}
          >
            <Icon name="close" size={12} />
          </ActionIcon>
        )}
      </Group>
      <Autocomplete
        aria-label={t`Column ${columnNumber} type`}
        placeholder={t`Type`}
        size="sm"
        mt="xs"
        data={[...CAST_TYPE_SUGGESTIONS]}
        value={column.cast_type}
        onChange={(castType) => onChange({ ...column, cast_type: castType })}
      />
    </Box>
  );
}

type CellInputProps = {
  label: string;
  value: DataTestRowValue;
  onChange: (text: string) => void;
};

function CellInput({ label, value, onChange }: CellInputProps) {
  return (
    <TextInput
      aria-label={label}
      size="sm"
      placeholder="null"
      value={getCellText(value)}
      onChange={(event) => onChange(event.target.value)}
    />
  );
}
