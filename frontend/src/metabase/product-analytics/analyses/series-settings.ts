import { t } from "ttag";

import { color } from "metabase/ui/colors";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { VisualizationSettings } from "metabase-types/api";

import type { ColorSlot } from "./types";

const SERIES_COLOR_NAME = "accent0";

/** The key of the one color a chart with a single series lets the user pick. */
const SERIES_COLOR_KEY = "series";

/**
 * The color of a single series: the one the user picked. Without one, the one
 * color product analytics charts share, rather than one hashed from the
 * series's name; the color name keeps it following the active palette.
 */
const getSeriesColor = (
  colors: Record<string, string>,
): { color: string; color_name?: string } => {
  const pickedColor = colors[SERIES_COLOR_KEY];
  return pickedColor !== undefined
    ? { color: pickedColor }
    : { color: color(SERIES_COLOR_NAME), color_name: SERIES_COLOR_NAME };
};

/** A metric as a chart's single series, in the series's color. */
export const getSeriesSettings = (
  metric: string,
  title: string,
  colors: Record<string, string>,
): Pick<VisualizationSettings, "series_settings"> => ({
  series_settings: {
    [metric]: { title, ...getSeriesColor(colors) },
  },
});

/** The color slot of a chart with a single series. */
export const getSeriesColorSlot = (
  colors: Record<string, string>,
): ColorSlot => ({
  key: SERIES_COLOR_KEY,
  label: t`Color`,
  color: getSeriesColor(colors).color,
});

/** Axis titles, in place of the result's column names. */
export const getAxisTitleSettings = ({
  x,
  y,
}: {
  x: string;
  y: string;
}): Pick<
  VisualizationSettings,
  "graph.x_axis.title_text" | "graph.y_axis.title_text"
> => ({
  "graph.x_axis.title_text": x,
  "graph.y_axis.title_text": y,
});

/** Shows a column of shares from 0 to 1 as percents. */
export const getPercentColumnSettings = (
  column: string,
): Pick<VisualizationSettings, "column_settings"> => ({
  column_settings: {
    [getColumnKey({ name: column })]: { number_style: "percent" },
  },
});
