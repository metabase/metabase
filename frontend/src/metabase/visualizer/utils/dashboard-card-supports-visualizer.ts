import { isCartesianChart, visualizations } from "metabase/viz-core";
import type { VisualizationDisplay } from "metabase-types/api";

export function isVisualizerSupportedVisualization(
  display: VisualizationDisplay | null | undefined,
) {
  if (!display) {
    return false;
  }

  return visualizations.get(display)?.supportsVisualizer;
}

export function isDisabledForVisualizer(
  display: VisualizationDisplay | null | undefined,
) {
  if (!display) {
    return false;
  }

  return visualizations.get(display)?.disableVisualizer;
}

// These charts show the data in their own way, not as a chart that the
// visualization editor can show with only a part of the columns.
const DISPLAYS_WITHOUT_EDITOR: VisualizationDisplay[] = [
  "table",
  "pivot",
  "object",
  "list",
];

/**
 * The visualization editor can edit the settings of a card with this chart
 * type. Only the chart types that the visualizer supports can have several
 * series.
 */
export function isVisualizationEditorSupported(
  display: VisualizationDisplay | null | undefined,
) {
  if (!display) {
    return false;
  }
  return (
    isVisualizerSupportedVisualization(display) ||
    (!isDisabledForVisualizer(display) &&
      !DISPLAYS_WITHOUT_EDITOR.includes(display))
  );
}

/**
 * The visualization editor can add series of other questions to a chart with
 * this type. Only the charts with an x-axis that the visualizer supports can
 * have them.
 */
export function canEditorAddSeries(
  display: VisualizationDisplay | null | undefined,
) {
  return (
    display != null &&
    isCartesianChart(display) &&
    Boolean(isVisualizerSupportedVisualization(display))
  );
}
