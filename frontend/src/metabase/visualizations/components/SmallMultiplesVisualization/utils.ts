import type { ClickObject } from "metabase/visualizations/types";
import {
  type ComputedVisualizationSettings,
  type LegendItem,
  type RenderingContext,
  type SmallMultiples,
  extractRemappings,
  getCartesianChartModel,
  getComputedSettingsForSeries,
  getLegendItems,
  getSmallMultiples,
  getVisualizationTransformed,
  isSmallMultiplesCard,
} from "metabase/viz-core";
import type {
  DatasetColumn,
  RawSeries,
  RowValue,
  Series,
  SeriesCard,
  SingleSeries,
  VirtualCard,
  VisualizationSettings,
} from "metabase-types/api";

type MaybeLoadedSeries = SingleSeries | { card: SeriesCard | VirtualCard };

export const hasSmallMultiples = (
  rawSeries: readonly MaybeLoadedSeries[] | null | undefined,
): boolean =>
  rawSeries?.length === 1 && isSmallMultiplesCard(rawSeries[0].card);

// "Stack series" splits a chart into panels, which a chart of one group
// can't have, and turns stacking off for the whole chart.
const withoutSplitPanels = (series: SingleSeries): SingleSeries =>
  series.card.visualization_settings["graph.split_panels"] === true
    ? {
        ...series,
        card: {
          ...series.card,
          visualization_settings: {
            ...series.card.visualization_settings,
            "graph.split_panels": false,
          },
        },
      }
    : series;

export type SmallMultiplesCharts = SmallMultiples & {
  rawSeries: RawSeries;
  series: Series;
  settings: ComputedVisualizationSettings;
};

type SmallMultiplesChartsOpts = {
  rawSeries: readonly MaybeLoadedSeries[] | null | undefined;
  settings?: VisualizationSettings;
  enableEntityNavigation?: boolean;
};

/**
 * The groups' charts all get the settings of the whole result, so they share
 * colors. `null` for a card to draw as one chart, which then shows its own
 * loading and errors.
 */
export const getSmallMultiplesCharts = ({
  rawSeries,
  settings: settingsOverride,
  enableEntityNavigation,
}: SmallMultiplesChartsOpts): SmallMultiplesCharts | null => {
  const [single] = rawSeries ?? [];
  if (
    !hasSmallMultiples(rawSeries) ||
    single === undefined ||
    !("data" in single) ||
    single.data == null
  ) {
    return null;
  }
  const chartSeries = [withoutSplitPanels(single)];
  const { series, visualization } = getVisualizationTransformed(
    extractRemappings(chartSeries),
  );
  const settings =
    settingsOverride ??
    getComputedSettingsForSeries(series, { enableEntityNavigation });
  try {
    visualization?.checkRenderable?.(series, settings);
  } catch {
    return null;
  }
  const multiples = getSmallMultiples(chartSeries, settings);
  return multiples !== null
    ? { ...multiples, rawSeries: chartSeries, series, settings }
    : null;
};

export const withGroupDimension = (
  clicked: ClickObject,
  column: DatasetColumn,
  value: RowValue,
): ClickObject => {
  const { dimensions } = clicked;
  const hasGroup = dimensions?.some(
    (dimension) => dimension.column.name === column.name,
  );
  return dimensions === undefined || hasGroup
    ? clicked
    : { ...clicked, dimensions: [...dimensions, { column, value }] };
};

type LegendOpts = {
  rawSeries: RawSeries;
  settings: ComputedVisualizationSettings;
  column: DatasetColumn;
  renderingContext: RenderingContext;
  showAllLegendItems?: boolean;
};

/**
 * The series of the whole result. Empty when the groups are the series, since
 * each chart's label names its one series.
 */
export const getSharedLegendItems = ({
  rawSeries,
  settings,
  column,
  renderingContext,
  showAllLegendItems,
}: LegendOpts): LegendItem[] => {
  const [, breakoutDimension] = settings["graph.dimensions"] ?? [];
  if (breakoutDimension === column.name) {
    return [];
  }
  const { seriesModels } = getCartesianChartModel(
    extractRemappings(rawSeries),
    settings,
    [],
    renderingContext,
  );
  return getLegendItems(seriesModels, showAllLegendItems);
};
