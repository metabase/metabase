import cx from "classnames";
import { memo, useEffect, useMemo } from "react";
import { c, t } from "ttag";

import { Box, UnstyledButton, useMantineTheme } from "metabase/ui";
import { assignLazily } from "metabase/utils/merge-lazily";
import NoResultsView from "metabase/visualizations/components/Visualization/NoResultsView";
import { SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE } from "metabase/visualizations/lib/save-chart-image";
import type { VisualizationProps } from "metabase/visualizations/types";
import type { ColumnSettings, DatasetColumn } from "metabase-types/api";

import S from "./CohortTable.module.css";
import { COHORT_TABLE_DEFINITION } from "./definition";
import type {
  CohortCellColors,
  CohortColumns,
  CohortGrid,
  CohortTableSettings,
} from "./types";
import {
  formatCellValue,
  formatCohortLabel,
  formatInitialCount,
  formatPeriodHeader,
  getCellClickObject,
  getCellColors,
  getCellTooltipData,
  getCellValue,
  getCohortColumns,
  getScaleMaxes,
  hasUnreachedPeriods,
  pivotCohorts,
} from "./utils";

const CohortTableComponent = ({
  rawSeries,
  settings,
  onRender,
  onVisualizationClick,
  visualizationIsClickable,
  onHoverChange,
}: VisualizationProps) => {
  const [{ data }] = rawSeries;
  const tooltipColumns = getCohortSettings(settings)["cohort.tooltip_columns"];
  const columns = useMemo(() => getCohortColumns(data.cols), [data.cols]);
  const grid = useMemo(
    () => pivotCohorts(data, tooltipColumns),
    [data, tooltipColumns],
  );

  const hasBlankCells = hasUnreachedPeriods(grid);
  // With no dependencies: the host forgets its warnings whenever the series or
  // the settings change, and only reports a change of them.
  useEffect(() => {
    onRender({
      warnings: hasBlankCells
        ? [
            t`Later cohorts have had less time to come back, so their later periods are blank. That is not missing data.`,
          ]
        : [],
    });
  });

  if (columns === null) {
    return null;
  }
  if (grid.rows.length === 0) {
    return <NoResultsView />;
  }

  return (
    <CohortGridView
      grid={grid}
      columns={columns}
      settings={settings}
      visualizationIsClickable={visualizationIsClickable}
      onVisualizationClick={onVisualizationClick}
      onHoverChange={onHoverChange}
    />
  );
};

const getCohortSettings = (settings: VisualizationProps["settings"]) =>
  // The computed settings are typed loosely. The definition gives each of the
  // cohort keys a default and checks its stored value.
  settings as CohortTableSettings;

type CohortGridViewProps = Pick<
  VisualizationProps,
  | "settings"
  | "visualizationIsClickable"
  | "onVisualizationClick"
  | "onHoverChange"
> & {
  grid: CohortGrid;
  columns: CohortColumns;
};

// Memoized because the host renders the chart again on every hover, and a
// table by day has thousands of cells. None of these props change then.
const CohortGridView = memo(function CohortGridView({
  grid,
  columns,
  settings,
  visualizationIsClickable,
  onVisualizationClick,
  onHoverChange,
}: CohortGridViewProps) {
  const cohortSettings = getCohortSettings(settings);
  const valueFormat = cohortSettings["cohort.value_format"];
  const baseColor = cohortSettings["cohort.color"];
  const colorScale = cohortSettings["cohort.color_scale"];
  const showInitialCount = cohortSettings["cohort.show_initial_count"];
  const density = cohortSettings["cohort.density"];

  const surfaceColor = useMantineTheme().fn.themeColor(
    "background_page-primary",
  );
  const scaleMaxes = useMemo(
    () => getScaleMaxes(grid, valueFormat, colorScale),
    [grid, valueFormat, colorScale],
  );

  const periodHeaders = useMemo(
    () => grid.offsets.map((offset) => formatPeriodHeader(columns, offset)),
    [grid, columns],
  );

  const getColumnSettings = (column: DatasetColumn): ColumnSettings =>
    settings.column?.(column) ?? { column };
  const leadColumns = showInitialCount ? "auto auto" : "auto";

  return (
    // The scroller is absolutely positioned so the grid adds nothing to the
    // card's height: the card keeps its size and the grid scrolls inside it.
    <Box className={S.container} flex={1} pos="relative">
      <Box
        pos="absolute"
        inset={0}
        style={{ overflow: "auto" }}
        {...{ [SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE]: true }}
      >
        <div
          role="table"
          aria-label={t`Cohorts`}
          className={S.root}
          data-show-initial-count={showInitialCount}
          data-density={density}
          style={{
            gridTemplateColumns: `${leadColumns} repeat(${grid.offsets.length}, minmax(var(--cohort-cell-min-width), 1fr))`,
          }}
        >
          <div role="row" className={S.headerRow}>
            <div role="presentation" className={S.frozen}>
              <div role="columnheader" className={S.headerLabel}>
                {t`Cohort`}
              </div>
              {showInitialCount && (
                <div role="columnheader" className={S.header}>
                  {t`Initial count`}
                </div>
              )}
            </div>
            {periodHeaders.map((header) => (
              <div key={header} role="columnheader" className={S.header}>
                {header}
              </div>
            ))}
          </div>
          {grid.rows.map((row) => {
            const label = formatCohortLabel(row, columns, getColumnSettings);
            return (
              <div key={String(row.cohort)} role="row" className={S.row}>
                <div role="presentation" className={S.frozen}>
                  <div role="rowheader" className={S.label}>
                    {label}
                  </div>
                  {showInitialCount && (
                    <div role="cell" className={S.initialCount}>
                      {formatInitialCount(row, columns, getColumnSettings)}
                    </div>
                  )}
                </div>
                {grid.offsets.map((offset, index) => {
                  const cell = row.cells.get(offset);
                  if (cell === undefined) {
                    return <div key={offset} role="cell" />;
                  }
                  const text = formatCellValue(
                    cell,
                    valueFormat,
                    columns,
                    getColumnSettings,
                  );
                  // A dashboard reads the card's click behavior from the settings.
                  const clicked = {
                    ...getCellClickObject(row, cell, columns),
                    settings,
                  };
                  return (
                    <CohortTableCell
                      key={offset}
                      text={text}
                      buttonLabel={
                        visualizationIsClickable(clicked)
                          ? getCellLabel(label, periodHeaders[index], text)
                          : null
                      }
                      colors={getCellColors(
                        getCellValue(cell, valueFormat),
                        scaleMaxes.get(offset) ?? 0,
                        baseColor,
                        surfaceColor,
                      )}
                      onClick={(element) =>
                        onVisualizationClick({ ...clicked, element })
                      }
                      onHover={(element) =>
                        onHoverChange({
                          element,
                          data: getCellTooltipData(
                            row,
                            cell,
                            columns,
                            text,
                            getColumnSettings,
                          ),
                        })
                      }
                      onLeave={() => onHoverChange(null)}
                    />
                  );
                })}
              </div>
            );
          })}
        </div>
      </Box>
    </Box>
  );
});

const getCellLabel = (cohort: string, period: string, value: string) =>
  c(
    "{0} is a cohort such as a week, {1} is a period such as Week 2, {2} is a value",
  ).t`${cohort}, ${period}: ${value}`;

type CohortTableCellProps = {
  text: string;
  /** A cell that can be clicked is a button with this label. */
  buttonLabel: string | null;
  colors: CohortCellColors;
  onClick: (element: Element) => void;
  onHover: (element: Element) => void;
  onLeave: () => void;
};

const CohortTableCell = ({
  text,
  buttonLabel,
  colors,
  onClick,
  onHover,
  onLeave,
}: CohortTableCellProps) => (
  <div
    role="cell"
    className={cx(S.cell, { [S.clickable]: buttonLabel !== null })}
    style={{ background: colors.background, color: colors.text }}
    onMouseEnter={(event) => onHover(event.currentTarget)}
    onMouseLeave={onLeave}
  >
    {buttonLabel !== null ? (
      <UnstyledButton
        className={S.cellButton}
        aria-label={buttonLabel}
        onClick={(event) => onClick(event.currentTarget)}
        onFocus={(event) => onHover(event.currentTarget)}
        onBlur={onLeave}
      >
        {text}
      </UnstyledButton>
    ) : (
      text
    )}
  </div>
);

export const CohortTable = assignLazily(
  CohortTableComponent,
  COHORT_TABLE_DEFINITION,
);
