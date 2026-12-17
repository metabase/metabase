import { type ReactNode, useMemo } from "react";
import { t } from "ttag";

import { Stack } from "../../layout/Stack";
import { Text } from "../../typography/Text";
import { Ellipsified } from "../Ellipsified";
import {
  TreeTable,
  type TreeTableColumnDef,
  useTreeTableInstance,
} from "../TreeTable";

type CellValue = string | number | boolean | null;
type RowEntry = {
  id: string;
  values: Readonly<Record<string, CellValue>>;
};

export interface TestDataRowsProps {
  data: {
    format: "rows";
    columns: readonly {
      name: string;
      cast_type?: string;
      database_type?: string;
    }[];
    rows: readonly RowEntry["values"][];
  };
  rowsLabel: string;
  emptyLabel?: string;
  missingLabel?: string;
  showColumnTypes?: boolean;
  sortable?: boolean;
  formatValue?: (value: CellValue | undefined) => string;
  renderRowLabel?: (index: number) => ReactNode;
  preview?: {
    maxRows: number;
    maxColumns: number;
    truncatedLabel: ReactNode;
  };
}

const PADDING = "var(--test-cell-padding, var(--mantine-spacing-md))";
const TABLE_STYLES = {
  headerCell: { padding: PADDING },
  cell: { padding: PADDING },
  row: { maxHeight: `calc(1.25rem + 2 * ${PADDING})` },
};

function defaultFormat(value: CellValue) {
  if (typeof value !== "string") {
    return String(value);
  }
  const decomposed = value.normalize() !== value;
  if (
    !decomposed &&
    value !== "" &&
    value !== "null" &&
    !/^ | $| {2}|(?! )[\p{C}\p{Z}]/u.test(value)
  ) {
    return value;
  }

  return JSON.stringify(value).replace(
    decomposed ? /[^\x20-\x7e]/g : /[\p{C}\p{Z}]/gu,
    (char) => {
      if (char === " ") {
        return char;
      }
      let escaped = "";
      for (let i = 0; i < char.length; i++) {
        escaped += `\\u${char.charCodeAt(i).toString(16).padStart(4, "0")}`;
      }
      return escaped;
    },
  );
}

export function TestDataRows({
  data,
  rowsLabel,
  emptyLabel = t`No rows`,
  missingLabel = t`Missing`,
  preview,
  formatValue,
  renderRowLabel,
  showColumnTypes = false,
  sortable = true,
}: TestDataRowsProps) {
  const { maxRows, maxColumns } = preview ?? {};
  const rows = useMemo(
    () =>
      data.rows
        .slice(0, maxRows)
        .map((values, index) => ({ id: String(index), values })),
    [data.rows, maxRows],
  );
  const columns = useMemo((): TreeTableColumnDef<RowEntry>[] => {
    const result = data.columns
      .slice(0, maxColumns)
      .map<TreeTableColumnDef<RowEntry>>(
        ({ name, cast_type, database_type }, index) => {
          const type = cast_type ?? database_type;
          return {
            id: `column-${index}`,
            header:
              showColumnTypes && type
                ? () => (
                    <Stack gap={0} miw={0}>
                      <Ellipsified fw="bold">{name}</Ellipsified>
                      <Ellipsified c="text-secondary" size="sm">
                        {type}
                      </Ellipsified>
                    </Stack>
                  )
                : name,
            minWidth: 80,
            accessorFn: ({ values }) => {
              const value = Object.hasOwn(values, name)
                ? values[name]
                : undefined;
              if (formatValue) {
                return formatValue(value);
              }
              return value === undefined ? missingLabel : defaultFormat(value);
            },
            cell: ({ getValue }) => (
              <Ellipsified style={{ whiteSpace: "pre" }}>
                {String(getValue())}
              </Ellipsified>
            ),
          };
        },
      );
    if (renderRowLabel) {
      result.unshift({
        id: "label",
        header: "",
        width: "auto",
        minWidth: 128,
        cell: ({ row }) => renderRowLabel(row.index),
      });
    }
    return result;
  }, [
    data.columns,
    maxColumns,
    formatValue,
    missingLabel,
    renderRowLabel,
    showColumnTypes,
  ]);

  const instance = useTreeTableInstance({
    data: rows,
    columns,
    getNodeId: (entry) => entry.id,
    enableSorting: sortable,
  });
  const truncated =
    preview &&
    (data.rows.length > preview.maxRows ||
      data.columns.length > preview.maxColumns);

  return (
    <>
      <TreeTable
        instance={instance}
        static
        hierarchical={false}
        ariaLabel={rowsLabel}
        styles={TABLE_STYLES}
      />
      {rows.length === 0 && (
        <Text p={PADDING} c="text-secondary">
          {emptyLabel}
        </Text>
      )}
      {truncated && (
        <Text p={PADDING} c="text-secondary">
          {preview.truncatedLabel}
        </Text>
      )}
    </>
  );
}
