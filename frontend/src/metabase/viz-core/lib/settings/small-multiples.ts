import { t } from "ttag";

import type { Series, VisualizationSettings } from "metabase-types/api";

import type { VisualizationSettingsDefinitions } from "../../types";

/** The column the chart has a chart per value of. `null` for one chart. */
export const getSmallMultiplesColumn = (
  settings: VisualizationSettings | undefined,
): string | null => {
  const column = settings?.["small_multiples.column"];
  return typeof column === "string" && column !== "" ? column : null;
};

const getBreakoutDimension = (
  settings: VisualizationSettings,
): string | null => {
  const [, breakoutDimension] = settings["graph.dimensions"] ?? [];
  return breakoutDimension ?? null;
};

/**
 * Whether the chart is split by its breakout dimension, so each small multiple
 * has one series. Split by any other column, each has all of the series.
 */
export const hasOneSeriesPerSmallMultiple = (
  settings: VisualizationSettings,
): boolean => {
  const column = getSmallMultiplesColumn(settings);
  return column !== null && column === getBreakoutDimension(settings);
};

export const isProductAnalysisSeries = (series: Series): boolean =>
  series[0]?.card.type === "product-analysis";

export const SMALL_MULTIPLES_SETTINGS: VisualizationSettingsDefinitions = {
  "small_multiples.column": {
    getSection: () => t`Display`,
    get title() {
      return t`Stack series`;
    },
    widget: "toggle",
    inline: true,
    getWrapperStyle: () => ({
      marginBottom: "1rem",
    }),
    // A transformed series no longer has the column it was split by.
    useRawSeries: true,
    isValid: (series, settings) => {
      const column = getSmallMultiplesColumn(settings);
      return (
        column === null ||
        (series.length === 1 &&
          series[0].data.cols.some(({ name }) => name === column))
      );
    },
    getHidden: (series, settings) => {
      const column = getSmallMultiplesColumn(settings);
      const breakoutDimension = getBreakoutDimension(settings);
      const canToggle =
        breakoutDimension !== null &&
        (column === null || column === breakoutDimension);
      return !isProductAnalysisSeries(series) || !canToggle;
    },
    getProps: (_series, settings, onChange) => ({
      value: getSmallMultiplesColumn(settings) !== null,
      onChange: (isSplit: boolean) =>
        onChange(isSplit ? getBreakoutDimension(settings) : null),
    }),
  },
};
