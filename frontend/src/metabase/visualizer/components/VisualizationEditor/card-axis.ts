import type {
  CardDimensionOptions,
  VisualizerDimensionAxis,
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
