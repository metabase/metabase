import * as Lib from "metabase-lib";
import type { MetricDefinition } from "metabase-lib/metric";
import * as LibMetric from "metabase-lib/metric";

import type { DefinitionSource } from "./definition-sources";
import {
  type DimensionFilterValue,
  buildDimensionFilterClause,
  parseFilter,
} from "./dimension-filters";
import { type MetricSlot, findSourceSlot } from "./metric-slots";

export type MeasureRequiredFilterViolation = {
  query: Lib.Query;
  violation: Lib.RequiredFilterViolation;
};

export type MissingRequiredFilter = MeasureRequiredFilterViolation & {
  source: DefinitionSource;
  dimension: LibMetric.DimensionMetadata | null;
};

export type ActionableMissingRequiredFilter = Omit<
  MissingRequiredFilter,
  "dimension"
> & {
  dimension: LibMetric.DimensionMetadata;
};

/**
 * The required filter rule that `definition` breaks, or null. Only a Measure
 * that is not older than the rule of its Table can break it.
 */
export function getRequiredFilterViolation(
  definition: MetricDefinition,
): MeasureRequiredFilterViolation | null {
  // A Measure of a Table with no rule is not compiled.
  if (!LibMetric.sourceMeasureHasRequiredFilter(definition)) {
    return null;
  }

  const query = LibMetric.toQuery(definition);
  const violation = Lib.requiredFilterViolation(query);
  const createdAt = LibMetric.sourceMeasureCreatedAt(definition) ?? undefined;
  if (!violation || Lib.isPreExistingQuestion(query, createdAt, query)) {
    return null;
  }
  return { query, violation };
}

/**
 * Required filter violations across `sources` after applying any active
 * dimension filter (`modifiedDefinitionsBySlotIndex`), paired with the
 * source's matching filterable dimension (or null when none exists).
 */
export function getMissingRequiredFilters(
  sources: DefinitionSource[],
  metricSlots: MetricSlot[],
  modifiedDefinitionsBySlotIndex: Map<number, MetricDefinition>,
): MissingRequiredFilter[] {
  return sources.flatMap((source) => {
    const slot = findSourceSlot(metricSlots, source);
    const definition =
      slot && modifiedDefinitionsBySlotIndex.get(slot.slotIndex);
    const found = definition && getRequiredFilterViolation(definition);
    if (!found) {
      return [];
    }
    const dimension = LibMetric.dimensionForColumn(
      source.definition,
      found.violation.column,
    );
    return [{ source, ...found, dimension }];
  });
}

/**
 * Whether `filter` is the sole filter satisfying `definition`'s required
 * filter rule, so removing it would violate the rule.
 */
export function isLockedRequiredFilter(
  definition: MetricDefinition,
  filter: LibMetric.FilterClause,
): boolean {
  if (
    !LibMetric.sourceMeasureHasRequiredFilter(definition) ||
    getRequiredFilterViolation(definition) !== null
  ) {
    return false;
  }
  return (
    getRequiredFilterViolation(LibMetric.removeClause(definition, filter)) !==
    null
  );
}

/**
 * Adds `filter`, a filter of `query` on `column`, to `definition`. Null when the
 * viewer cannot express it.
 */
export function addRequiredFilter(
  definition: MetricDefinition,
  query: Lib.Query,
  column: Lib.ColumnMetadata,
  filter: Lib.Filterable,
): MetricDefinition | null {
  const dimension = LibMetric.dimensionForColumn(definition, column);
  const value = toDimensionFilterValue(query, filter);
  if (!dimension || !value) {
    return null;
  }

  const clause = buildDimensionFilterClause(dimension, value);
  // The filter pill and the URL read the clause back.
  return parseFilter(definition, clause)
    ? LibMetric.filter(definition, clause)
    : null;
}

/**
 * `definition` with the default value of the required filter that it breaks, and
 * no default segment. Returns `definition` when there is no default value that
 * the viewer can express.
 */
export function withRequiredFilterDefault(
  definition: MetricDefinition,
): MetricDefinition {
  const found = getRequiredFilterViolation(definition);
  if (!found) {
    return definition;
  }

  const { query } = Lib.applyRequiredFilterDefault(found.query);
  const filter = Lib.filters(query, 0).find((filter) =>
    Lib.isRequiredFilterClause(query, 0, filter),
  );
  if (!filter) {
    return definition;
  }
  return (
    addRequiredFilter(definition, query, found.violation.column, filter) ??
    definition
  );
}

function toDimensionFilterValue(
  query: Lib.Query,
  filter: Lib.Filterable,
): DimensionFilterValue | null {
  const stringParts = Lib.stringFilterParts(query, 0, filter);
  if (stringParts) {
    const { operator, values, options } = stringParts;
    return { type: "string", operator, values, options };
  }

  const numberParts = Lib.numberFilterParts(query, 0, filter);
  if (numberParts) {
    const { operator, values } = numberParts;
    return { type: "number", operator, values };
  }

  const coordinateParts = Lib.coordinateFilterParts(query, 0, filter);
  if (coordinateParts) {
    const { operator, values, longitudeColumn } = coordinateParts;
    // A filter on a pair of columns has no viewer form.
    return longitudeColumn ? null : { type: "coordinate", operator, values };
  }

  const booleanParts = Lib.booleanFilterParts(query, 0, filter);
  if (booleanParts) {
    const { operator, values } = booleanParts;
    return { type: "boolean", operator, values };
  }

  const specificDateParts = Lib.specificDateFilterParts(query, 0, filter);
  if (specificDateParts) {
    const { operator, values, hasTime } = specificDateParts;
    return { type: "specific-date", operator, values, hasTime };
  }

  const relativeDateParts = Lib.relativeDateFilterParts(query, 0, filter);
  if (relativeDateParts) {
    const { unit, value, offsetUnit, offsetValue, options } = relativeDateParts;
    return {
      type: "relative-date",
      unit,
      value,
      offsetUnit,
      offsetValue,
      options,
    };
  }

  const excludeDateParts = Lib.excludeDateFilterParts(query, 0, filter);
  if (excludeDateParts) {
    const { operator, unit, values } = excludeDateParts;
    return { type: "exclude-date", operator, unit, values };
  }

  const timeParts = Lib.timeFilterParts(query, 0, filter);
  if (timeParts) {
    const { operator, values } = timeParts;
    return { type: "time", operator, values };
  }

  const defaultParts = Lib.defaultFilterParts(query, 0, filter);
  return defaultParts
    ? { type: "default", operator: defaultParts.operator }
    : null;
}
