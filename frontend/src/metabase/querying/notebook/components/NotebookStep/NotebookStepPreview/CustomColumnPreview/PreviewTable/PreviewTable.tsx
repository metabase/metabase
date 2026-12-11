import cx from "classnames";
import { useMemo } from "react";

import {
  BodyCell,
  type BodyCellVariant,
  HeaderCellPill,
  HeaderCellWrapper,
} from "metabase/data-grid";
import { Box } from "metabase/ui";
import { formatValue } from "metabase/value-formatting";
import {
  getComputedSettingsForSeries,
  getTitleForColumn,
} from "metabase/viz-core";
import { isFK, isPK } from "metabase-lib/v1/types/utils/isa";
import type { DatasetColumn, RawSeries, RowValue } from "metabase-types/api";

import S from "./PreviewTable.module.css";

type PreviewTableProps = {
  series: RawSeries;
  calculatedStart: number;
  isInert?: boolean;
};

/**
 * The preview rows in the header and body cells of the data grid, with the column
 * formatting of a table question. Remapped columns show their stored values.
 */
export function PreviewTable({
  series,
  calculatedStart,
  isInert = false,
}: PreviewTableProps) {
  const { rows } = series[0].data;
  const columns = useMemo(() => {
    const settings = getComputedSettingsForSeries(series);
    return series[0].data.cols.map((col) => {
      const columnSettings = settings.column?.(col) ?? { column: col };
      return {
        title: getTitleForColumn(col, series, settings),
        align: columnSettings.text_align ?? "left",
        variant: getCellVariant(col),
        format: (value: RowValue) =>
          value === null
            ? null
            : formatValue(value, {
                ...columnSettings,
                type: "cell",
                jsx: true,
                rich: true,
                collapseNewlines: true,
              }),
      };
    });
  }, [series]);

  const getCellClassName = (index: number) =>
    cx(S.cell, {
      [S.firstCalculated]: index === calculatedStart && index > 0,
    });

  return (
    <Box className={S.container} data-testid="custom-column-preview-table">
      {/* inert on the table, not the container, so that an out-of-date table scrolls */}
      <table className={S.table} inert={isInert}>
        <thead>
          <tr>
            {columns.map((column, index) => (
              <th key={index} className={cx(getCellClassName(index), S.header)}>
                <HeaderCellWrapper align={column.align}>
                  <HeaderCellPill name={column.title} align={column.align} />
                </HeaderCellWrapper>
              </th>
            ))}
            <th className={cx(S.filler, S.header)} />
          </tr>
        </thead>
        <tbody>
          {rows.map((row, rowIndex) => (
            <tr key={rowIndex}>
              {row.map((value, index) => (
                <td key={index} className={getCellClassName(index)}>
                  <BodyCell
                    className={S.bodyCell}
                    value={value}
                    columnId={String(index)}
                    rowIndex={rowIndex}
                    align={columns[index].align}
                    variant={columns[index].variant}
                    formatter={columns[index].format}
                  />
                </td>
              ))}
              <td className={S.filler} />
            </tr>
          ))}
        </tbody>
      </table>
    </Box>
  );
}

function getCellVariant(col: DatasetColumn): BodyCellVariant {
  return isPK(col) || isFK(col) ? "pill" : "text";
}
