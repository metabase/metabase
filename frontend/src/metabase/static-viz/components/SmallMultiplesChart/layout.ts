export const MAX_STATIC_SMALL_MULTIPLES = 12;

export const CHART_HEIGHT = 200;
export const MIN_FITTED_CHART_HEIGHT = 160;
export const LABEL_HEIGHT = 24;
export const NOTE_HEIGHT = 28;

interface LayoutInput {
  chartCount: number;
  groupCount: number;
  legendHeight: number;
  height: number | undefined;
  fitWithinBounds: boolean;
}

export interface SmallMultiplesLayout {
  chartCount: number;
  chartHeight: number;
  hasNote: boolean;
  height: number;
}

const getStackedLayout = ({
  chartCount,
  groupCount,
  legendHeight,
}: LayoutInput): SmallMultiplesLayout => {
  const hasNote = chartCount < groupCount;
  return {
    chartCount,
    chartHeight: CHART_HEIGHT,
    hasNote,
    height:
      legendHeight +
      chartCount * (LABEL_HEIGHT + CHART_HEIGHT) +
      (hasNote ? NOTE_HEIGHT : 0),
  };
};

/**
 * Without `fitWithinBounds` the image grows with its charts. With it, `height`
 * is the whole image: only the charts that stay readable are drawn, and they
 * share the height. A box too short for one chart still gets one.
 */
export const getSmallMultiplesLayout = (
  input: LayoutInput,
): SmallMultiplesLayout => {
  const { chartCount, groupCount, legendHeight, height, fitWithinBounds } =
    input;
  if (!fitWithinBounds || height === undefined) {
    return getStackedLayout(input);
  }

  const countFitting = (available: number) =>
    Math.min(
      Math.max(
        Math.floor(available / (LABEL_HEIGHT + MIN_FITTED_CHART_HEIGHT)),
        1,
      ),
      chartCount,
    );
  const chartsHeight = height - legendHeight;
  const hasNote = countFitting(chartsHeight) < groupCount;
  const available = hasNote ? chartsHeight - NOTE_HEIGHT : chartsHeight;
  const fittedCount = countFitting(available);

  return {
    chartCount: fittedCount,
    chartHeight: Math.max(
      Math.floor(available / fittedCount) - LABEL_HEIGHT,
      1,
    ),
    hasNote,
    height,
  };
};
