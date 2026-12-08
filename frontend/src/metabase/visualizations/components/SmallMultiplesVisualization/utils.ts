import type { ClickObject } from "metabase/visualizations/types";
import {
  type ComputedVisualizationSettings,
  type SmallMultiples,
  extractRemappings,
  getComputedSettingsForSeries,
  getSmallMultiples,
  getSmallMultiplesColumn,
  getVisualizationTransformed,
  withoutSplitPanels,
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
  rawSeries?.length === 1 &&
  getSmallMultiplesColumn(rawSeries[0].card.visualization_settings) !== null;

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
