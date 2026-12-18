import Color from "color";

import { deriveChartShadeColor } from "metabase/ui/colors/accents";
import { checkNumber, isNotNull } from "metabase/utils/types";
import type { RawSeries, RowValue } from "metabase-types/api";

import type { CartesianChartColumns } from "../../../lib/graph/columns";
import {
  fitTrendLineFunction,
  getTrendLineFunction,
} from "../../../lib/trends";
import type {
  ComputedVisualizationSettings,
  RenderingContext,
} from "../../../types";
import {
  X_AXIS_DATA_KEY,
  X_AXIS_RAW_VALUE_DATA_KEY,
} from "../constants/dataset";
import { msToDays, tryGetDate } from "../utils/timeseries";

import { getScaledMinAndMax } from "./axis";
import {
  getDatasetExtents,
  getKeyBasedDatasetTransform,
  getNormalizedDatasetTransform,
  scaleDataset,
  transformDataset,
} from "./dataset";
import type {
  ChartDataset,
  DataKey,
  Datum,
  NumericAxisScaleTransforms,
  SeriesModel,
  StackModel,
  TrendLineSeriesModel,
  TrendLinesModel,
  YAxisModel,
} from "./types";

type TrendFn = (days: number) => number;

const getTrendKeyForSeries = (dataKey: DataKey) => `${dataKey}_trend`;

const getTrendLineColor = (
  seriesModel: SeriesModel,
  customColor: string | undefined,
  renderingContext: RenderingContext,
) => {
  if (customColor != null) {
    return renderingContext.getColor(customColor);
  }

  return deriveChartShadeColor(
    Color(renderingContext.getColor(seriesModel.color)).hex(),
  );
};

const getTrendLineCustomization = (
  seriesModel: SeriesModel,
  settings: ComputedVisualizationSettings,
) => {
  const seriesSettings = settings.series?.(
    seriesModel.legacySeriesSettingsObjectKey,
  );
  return {
    customColor: seriesSettings?.["trendline.color"],
    style: seriesSettings?.["trendline.style"] ?? "solid",
  };
};

const hasDuplicateDimensionValues = (
  rows: RowValue[][],
  dimensionIndex: number,
): boolean => {
  if (dimensionIndex < 0) {
    return false;
  }

  const seen = new Set<RowValue>();
  for (const row of rows) {
    const value = row[dimensionIndex];
    if (value == null) {
      continue;
    }
    if (seen.has(value)) {
      return true;
    }
    seen.add(value);
  }

  return false;
};

const getDimensionColumnIndex = (
  cardIndex: number,
  rawSeries: RawSeries,
  settings: ComputedVisualizationSettings,
  cardsColumns?: CartesianChartColumns[],
): number => {
  if (cardsColumns?.[cardIndex]) {
    return cardsColumns[cardIndex].dimension.index;
  }

  const cols = rawSeries[cardIndex]?.data.cols ?? [];
  const dimensionName = settings["graph.dimensions"]?.[0];
  if (dimensionName != null) {
    const idx = cols.findIndex((col) => col.name === dimensionName);
    if (idx !== -1) {
      return idx;
    }
  }

  return cols.length > 0 ? 0 : -1;
};

const getClientFittedTrendFunction = (
  dataset: ChartDataset,
  dataKey: DataKey,
): TrendFn | null => {
  const points: [number, number][] = [];

  for (const datum of dataset) {
    const date = tryGetDate(datum[X_AXIS_DATA_KEY]);
    const value = datum[dataKey];
    if (date != null && typeof value === "number" && Number.isFinite(value)) {
      points.push([msToDays(date.valueOf()), value]);
    }
  }

  return fitTrendLineFunction(points);
};

const getSeriesModelsWithTrends = (
  rawSeries: RawSeries,
  seriesModels: SeriesModel[],
  settings: ComputedVisualizationSettings,
  sourceDataset: ChartDataset,
  cardsColumns?: CartesianChartColumns[],
): [SeriesModel, TrendFn][] => {
  return seriesModels
    .map((seriesModel) => {
      const seriesSetting = settings.series?.(
        seriesModel.legacySeriesSettingsObjectKey,
      );
      if (seriesSetting?.show_series_trendline === false) {
        return null;
      }
      // Breakout series do not support trend lines because the data grouping happens on the client
      if ("breakoutColumn" in seriesModel) {
        return null;
      }

      const cardIndex = rawSeries.findIndex(
        (series) =>
          series.card.id === seriesModel.cardId ||
          (series.card.id == null && seriesModel.cardId == null),
      );
      const seriesDataset = cardIndex >= 0 ? rawSeries[cardIndex].data : null;

      const insight = seriesDataset?.insights?.find(
        (insight) => insight.col === seriesModel.column.name,
      );

      if (!insight || !seriesDataset) {
        return null;
      }

      const dimensionIndex = getDimensionColumnIndex(
        cardIndex,
        rawSeries,
        settings,
        cardsColumns,
      );
      const isClientAggregated = hasDuplicateDimensionValues(
        seriesDataset.rows,
        dimensionIndex,
      );

      const trendFunction = isClientAggregated
        ? getClientFittedTrendFunction(sourceDataset, seriesModel.dataKey)
        : getTrendLineFunction(insight);

      if (!trendFunction) {
        return null;
      }

      const resultTuple: [SeriesModel, TrendFn] = [seriesModel, trendFunction];
      return resultTuple;
    })
    .filter(isNotNull);
};

// When y-axis auto range is disabled we limit trend line values with the y-axis ranges so that trend lines cannot expand them
const getLimitTrendLineTransform = (
  seriesModels: TrendLineSeriesModel[],
  yAxisModels: [YAxisModel | null, YAxisModel | null],
  yAxisScaleTransforms: NumericAxisScaleTransforms,
  settings: ComputedVisualizationSettings,
) => {
  const { customMin, customMax } = getScaledMinAndMax(
    settings,
    yAxisScaleTransforms,
  );

  return (datum: Datum) => {
    const transformedDatum = { ...datum };

    seriesModels.forEach((seriesModel) => {
      const axis = yAxisModels.find((yAxisModel) =>
        yAxisModel?.seriesKeys.includes(seriesModel.sourceDataKey),
      );

      if (!axis) {
        throw new Error(
          `Missing y-axis for series with key ${seriesModel.sourceDataKey}`,
        );
      }

      const trendValue = transformedDatum[seriesModel.dataKey];
      const minBoundary =
        customMin != null && customMin < axis.extent[0]
          ? customMin
          : axis.extent[0];
      const maxBoundary =
        customMax != null && customMax > axis.extent[1]
          ? customMax
          : axis.extent[1];

      if (checkNumber(trendValue) < minBoundary) {
        transformedDatum[seriesModel.dataKey] = minBoundary;
      } else if (checkNumber(trendValue) > maxBoundary) {
        transformedDatum[seriesModel.dataKey] = maxBoundary;
      }
    });

    return transformedDatum;
  };
};

export const getTrendLines = (
  rawSeries: RawSeries,
  yAxisModels: [YAxisModel | null, YAxisModel | null],
  yAxisScaleTransforms: NumericAxisScaleTransforms,
  seriesModels: SeriesModel[],
  chartDataset: ChartDataset,
  settings: ComputedVisualizationSettings,
  stackModels: StackModel[],
  renderingContext: RenderingContext,
  cardsColumns?: CartesianChartColumns[],
  unscaledDataset?: ChartDataset,
): TrendLinesModel | undefined => {
  if (!settings["graph.show_trendline"]) {
    return;
  }

  const visibleSeriesModels = seriesModels.filter(
    (seriesModel) => seriesModel.visible,
  );

  const seriesModelsWithTrends = getSeriesModelsWithTrends(
    rawSeries,
    visibleSeriesModels,
    settings,
    unscaledDataset ?? chartDataset,
    cardsColumns,
  );

  if (seriesModelsWithTrends.length === 0) {
    return;
  }

  const dataset = chartDataset.map((datum) => {
    const trendDatum: Datum = {
      [X_AXIS_DATA_KEY]: datum[X_AXIS_DATA_KEY],
    };

    seriesModelsWithTrends.forEach(([seriesModel, trendFn]) => {
      const trendLineDataKey = getTrendKeyForSeries(seriesModel.dataKey);

      const date = tryGetDate(
        datum[X_AXIS_RAW_VALUE_DATA_KEY] ?? datum[X_AXIS_DATA_KEY],
      );
      if (date != null) {
        trendDatum[trendLineDataKey] = trendFn(msToDays(date.valueOf()));
      }
    });

    return trendDatum;
  });

  const trendSeriesModels: TrendLineSeriesModel[] = seriesModelsWithTrends.map(
    ([seriesModel]) => {
      const { customColor, style } = getTrendLineCustomization(
        seriesModel,
        settings,
      );

      return {
        dataKey: getTrendKeyForSeries(seriesModel.dataKey),
        sourceDataKey: seriesModel.dataKey,
        name: `${seriesModel.name}; trend line`, // not used in UI
        color: getTrendLineColor(seriesModel, customColor, renderingContext),
        style,
        visible: true,
        column: seriesModel.column,
        columnIndex: seriesModel.columnIndex,
      };
    },
  );
  const dataKeys = trendSeriesModels.map((seriesModel) => seriesModel.dataKey);

  const scaledTrendDataset = scaleDataset(dataset, trendSeriesModels, settings);
  const transformedDataset = transformDataset(scaledTrendDataset, [
    {
      condition: settings["stackable.stack_type"] === "normalized",
      fn: getNormalizedDatasetTransform(
        stackModels.map((stackModel) => ({
          ...stackModel,
          seriesKeys: stackModel.seriesKeys.map(getTrendKeyForSeries),
        })),
      ),
    },
    getKeyBasedDatasetTransform(dataKeys, (value) =>
      yAxisScaleTransforms.toEChartsAxisValue(value),
    ),
    {
      condition: !settings["graph.y_axis.auto_range"],
      fn: getLimitTrendLineTransform(
        trendSeriesModels,
        yAxisModels,
        yAxisScaleTransforms,
        settings,
      ),
    },
  ]);

  return {
    dataset: transformedDataset,
    seriesModels: trendSeriesModels,
    extents: getDatasetExtents(dataKeys, transformedDataset),
  };
};
