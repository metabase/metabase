import cx from "classnames";
import { useEffect, useLayoutEffect, useMemo } from "react";

import { useLocale } from "metabase/common/hooks";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { PLUGIN_CONTENT_TRANSLATION } from "metabase/content-translation/plugins";
import {
  type BodyCellVariant,
  type ColumnOptions,
  DataGrid,
  type DataGridStylesProps,
  useDataGridInstance,
} from "metabase/data-grid";
import { ROW_HEIGHT } from "metabase/data-grid/constants";
import { Box, useMantineTheme } from "metabase/ui";
import { formatValue } from "metabase/value-formatting";
import { tableThemeToDataGridTheme } from "metabase/visualizations/components/TableInteractive/utils/table-theme-to-data-grid-theme";
import {
  getComputedSettingsForSeries,
  getTitleForColumn,
} from "metabase/viz-core";
import { isFK, isPK } from "metabase-lib/v1/types/utils/isa";
import type {
  DatasetColumn,
  RawSeries,
  RowValue,
  RowValues,
} from "metabase-types/api";

import type { FilterOutcomes } from "../types";

import { FilterOutcomeCell } from "./FilterOutcomeCell";
import S from "./PreviewGrid.module.css";
import { PreviewHeaderCell } from "./PreviewHeaderCell";

const GRID_CLASS_NAMES: DataGridStylesProps["classNames"] = {
  tableGrid: S.grid,
  bodyContainer: S.body,
};

const GRID_STYLES: DataGridStylesProps["styles"] = {
  bodyContainer: { backgroundSize: `100% ${ROW_HEIGHT}px` },
};

type PreviewGridProps = {
  series: RawSeries;
  calculatedStart: number;
  filterOutcomes?: FilterOutcomes;
  labelId?: string;
  isInert?: boolean;
};

/**
 * The preview rows in the shared data grid, without the interactions of a table
 * question. A divider separates the input columns from the calculated columns, and the
 * filter outcomes from the In result column.
 *
 * Titles and values go through the content translation dictionary, as in a table question.
 */
export function PreviewGrid({
  series,
  calculatedStart,
  filterOutcomes,
  labelId,
  isInert = false,
}: PreviewGridProps) {
  const theme = useMantineTheme();
  const tc = useTranslateContent();
  const { locale } = useLocale();
  const gridTheme = useMemo(
    () => tableThemeToDataGridTheme(theme.other.table, theme.other.fontSize),
    [theme],
  );
  const [{ data }] = series;
  const { cols, rows } = data;

  const columnsOptions = useMemo(() => {
    const settings = getComputedSettingsForSeries(series);
    return cols.map((col, index): ColumnOptions<RowValues, RowValue> => {
      const columnSettings = settings.column?.(col) ?? {};
      const isFilterOutcome =
        filterOutcomes !== undefined && index >= calculatedStart;
      const inResultIndex = filterOutcomes?.inResultIndex ?? null;
      const isInResultColumn = index === inResultIndex;
      const align = isFilterOutcome ? "left" : columnSettings.text_align;
      const cellVariant = getCellVariant(col);
      const name = PLUGIN_CONTENT_TRANSLATION.translateColumnDisplayName({
        displayName: getTitleForColumn(col, series, settings),
        tc,
        locale,
      });
      const dividerClassName = cx(
        getDividerClassName(index, calculatedStart),
        inResultIndex !== null && getDividerClassName(index, inResultIndex),
      );
      const cellClassName = cx(S.cell, dividerClassName);
      return {
        id: col.name,
        name,
        accessorFn: (row) => row[index],
        align,
        cellVariant,
        formatter: (value) =>
          isFilterOutcome ? (
            <FilterOutcomeCell
              isMatch={value === true}
              isInResultColumn={isInResultColumn}
            />
          ) : (
            formatValue(tc(value), {
              ...columnSettings,
              type: "cell",
              jsx: true,
              rich: true,
              collapseNewlines: true,
            })
          ),
        getCellClassName: () => cellClassName,
        header: () => (
          <PreviewHeaderCell
            name={name}
            align={align}
            className={cx(dividerClassName, {
              [S.pillColumnHeader]: cellVariant === "pill",
            })}
          />
        ),
      };
    });
  }, [series, cols, calculatedStart, filterOutcomes, tc, locale]);

  const grid = useDataGridInstance<RowValues, RowValue>({
    data: rows,
    columnsOptions,
    theme: gridTheme,
  });

  // the grid takes no aria props, and its ref is the role="grid" element
  const { gridRef } = grid;
  useEffect(() => {
    if (labelId !== undefined) {
      gridRef.current?.setAttribute("aria-labelledby", labelId);
    }
  }, [gridRef, labelId]);

  // inert on the rowgroups, not on the grid, so that an out-of-date grid still scrolls
  useLayoutEffect(() => {
    gridRef.current
      ?.querySelectorAll("[role='rowgroup']")
      .forEach((rowgroup) => rowgroup.toggleAttribute("inert", isInert));
  }, [gridRef, isInert, rows]);

  return (
    <Box className={S.root} data-testid="custom-column-preview-table">
      <DataGrid
        {...grid}
        classNames={GRID_CLASS_NAMES}
        styles={GRID_STYLES}
        isColumnReorderingDisabled
      />
    </Box>
  );
}

function getCellVariant(col: DatasetColumn): BodyCellVariant {
  return isPK(col) || isFK(col) ? "pill" : "text";
}

function getDividerClassName(index: number, dividerIndex: number) {
  const hasDivider = dividerIndex > 0;
  return cx({
    [S.beforeDivider]: hasDivider && index === dividerIndex - 1,
    [S.afterDivider]: hasDivider && index === dividerIndex,
  });
}
