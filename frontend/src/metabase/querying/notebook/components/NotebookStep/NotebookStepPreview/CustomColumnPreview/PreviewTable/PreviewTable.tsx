import cx from "classnames";
import { useMemo } from "react";

import {
  BodyCell,
  type CellAlign,
  HeaderCellPill,
  HeaderCellWrapper,
} from "metabase/data-grid";
import { Box } from "metabase/ui";
import { formatValue } from "metabase/value-formatting";
import { getComputedSettingsForSeries } from "metabase/viz-core";
import { isFK, isPK } from "metabase-lib/v1/types/utils/isa";
import type { RawSeries, RowValue } from "metabase-types/api";

import S from "./PreviewTable.module.css";

type PreviewTableProps = {
  series: RawSeries;
  calculatedStart: number;
};

/**
 * The preview rows in the header and body cells of the data grid, formatted as in a
 * table question.
 */
export function PreviewTable({ series, calculatedStart }: PreviewTableProps) {
  const { cols, rows } = series[0].data;
  const columns = useMemo(() => {
    const settings = getComputedSettingsForSeries(series);
    return cols.map((col) => {
      const columnSettings = settings.column?.(col) ?? { column: col };
      return {
        title: columnSettings._column_title_full ?? col.display_name,
        align: getAlign(columnSettings["text_align"]),
        variant: isPK(col) || isFK(col) ? ("pill" as const) : ("text" as const),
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
  }, [series, cols]);

  const getCellClassName = (index: number) =>
    cx(S.cell, {
      [S.firstCalculated]: index === calculatedStart && index > 0,
    });

  return (
    <Box className={S.container} data-testid="custom-column-preview-table">
      <table className={S.table}>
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

function getAlign(value: unknown): CellAlign {
  return value === "right" || value === "middle" ? value : "left";
}
