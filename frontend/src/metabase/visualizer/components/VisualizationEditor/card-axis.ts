import type {
  CardDimensionOptions,
  VisualizerDimensionAxis,
  VisualizerDimensionOption,
  VisualizerDimensionOverride,
} from "metabase-types/api";

/**
 * PROTOTYPE: the x-axis of a chart: the grouping of its main question, or the
 * column that the chart regroups the main question by. It needs only the
 * dimension options of the main question, not its data.
 */
export function getCardAxis(
  options: CardDimensionOptions | undefined,
  override: VisualizerDimensionOverride | undefined,
): VisualizerDimensionAxis | null {
  if (!options?.supported) {
    return null;
  }
  const column = override
    ? options.columns?.find(
        (column) =>
          column.fieldId === override.fieldId &&
          (column.sourceFieldId ?? null) === (override.sourceFieldId ?? null),
      )
    : options.current;
  if (!column) {
    return null;
  }
  return {
    key: column.categoryKey,
    temporalUnit: column.temporal
      ? (override?.temporalUnit ?? column.temporalUnit ?? null)
      : null,
    fieldId: column.fieldId,
    sourceFieldId: column.sourceFieldId,
    displayName: column.categoryName,
  };
}

// The chart types that show one number with no x-axis. A question in one of
// them can be grouped by a dimension, and the chart becomes a line or bar chart.
const NUMBER_DISPLAYS: string[] = ["scalar", "gauge", "progress"];

export const isNumberChart = (display: string | null | undefined) =>
  display != null && NUMBER_DISPLAYS.includes(display);

// The kinds of dimension a number chart can be grouped by automatically, the
// most useful first. A numeric column makes a poor x-axis.
const AUTO_GROUP_KIND_ORDER = ["time", "geo", "category", "boolean"];

/**
 * PROTOTYPE: the column to group a number chart's question by, so that it can
 * be combined with another question: a column of a dimension that both can be
 * grouped by. The other question's own grouping comes first, then time, then
 * the others. Null when they share no dimension.
 */
export function getSharedGroupingColumn(
  numberOptions: CardDimensionOptions | undefined,
  otherOptions: CardDimensionOptions | undefined,
): VisualizerDimensionOption | null {
  if (!numberOptions?.supported || !otherOptions?.supported) {
    return null;
  }
  const numberColumns = (numberOptions.columns ?? []).filter((column) =>
    AUTO_GROUP_KIND_ORDER.includes(column.kind),
  );
  const otherKeys = new Set(
    (otherOptions.columns ?? []).map((column) => column.categoryKey),
  );
  const shared = numberColumns.filter((column) =>
    otherKeys.has(column.categoryKey),
  );
  const ownGroupingKey = otherOptions.current?.categoryKey;
  const sorted = [...shared].sort(
    (a, b) =>
      Number(b.categoryKey === ownGroupingKey) -
        Number(a.categoryKey === ownGroupingKey) ||
      AUTO_GROUP_KIND_ORDER.indexOf(a.kind) -
        AUTO_GROUP_KIND_ORDER.indexOf(b.kind) ||
      // a column of the question's own table before one of a linked table
      Number(a.sourceFieldId != null) - Number(b.sourceFieldId != null),
  );
  return sorted[0] ?? null;
}
