import { t } from "ttag";

import { color } from "metabase/ui/colors";
import type { MetabaseAccentColorKey } from "metabase/ui/colors/types";
import type { AnalysisDisplayInfo } from "metabase-lib/analysis";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { VisualizationSettings } from "metabase-types/api";

import type { ColorSlot } from "./types";

const SERIES_COLOR_NAME = "accent0";

/** The key of the one color a chart with a single series lets the user pick. */
const SERIES_COLOR_KEY = "series";

/** Chart settings for a palette color, which follow the active palette. */
export const getColorSettings = (
  colorName: MetabaseAccentColorKey,
): { color: string; color_name: MetabaseAccentColorKey } => ({
  color: color(colorName),
  color_name: colorName,
});

type PickedColors = AnalysisDisplayInfo["display.colors"];

/**
 * The color of a single series. Unless the user picked a color, every product
 * analytics chart uses the same default, instead of a color based on the
 * series's name.
 */
const getSeriesColorName = (colors: PickedColors): MetabaseAccentColorKey =>
  colors[SERIES_COLOR_KEY] ?? SERIES_COLOR_NAME;

/** A metric as a chart's single series, in the series's color. */
export const getSeriesSettings = (
  metric: string,
  title: string,
  colors: PickedColors,
): Pick<VisualizationSettings, "series_settings"> => ({
  series_settings: {
    [metric]: { title, ...getColorSettings(getSeriesColorName(colors)) },
  },
});

/** The color slot of a chart with a single series. */
export const getSeriesColorSlot = (colors: PickedColors): ColorSlot => ({
  key: SERIES_COLOR_KEY,
  label: t`Color`,
  colorName: getSeriesColorName(colors),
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
