import * as Lib from "metabase-lib";
import type { Card } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import {
  type BuiltSeries,
  type DefaultGrouping,
  getGroupingColumns,
  isTimeUnit,
} from "./card-draft";

/** The id of the field behind a metric dimension, as the API sends it with a metric card. */
function getDimensionFieldId(dimension: Record<string, unknown>) {
  const sources: unknown[] = Array.isArray(dimension.sources)
    ? dimension.sources
    : [];
  const source = sources[0];
  const fieldId = isObject(source) ? source["field-id"] : null;
  return typeof fieldId === "number" ? fieldId : null;
}

/**
 * PROTOTYPE: what a saved metric is grouped by when the card says nothing else. The metric's own
 * query has no grouping: the server groups it by the metric's default dimension when it runs on a
 * dashboard, so the panel reads the same dimension to show what the chart shows. `null` when the
 * metric has no default dimension, or `series` has no column for it.
 */
export function getMetricDefaultGrouping(
  card: Card,
  series: BuiltSeries,
): DefaultGrouping | null {
  const dimensions: unknown = "dimensions" in card ? card.dimensions : null;
  const dimension = (Array.isArray(dimensions) ? dimensions : [])
    .filter(isObject)
    .find(
      (dimension) =>
        dimension.default === true && dimension.status !== "status/orphaned",
    );
  const fieldId = dimension == null ? null : getDimensionFieldId(dimension);
  if (dimension == null || fieldId == null) {
    return null;
  }
  const column = getGroupingColumns(series.base).find(
    (column) =>
      Lib.fieldSearchInfo(series.base.query, column).fieldId === fieldId,
  );
  const unit = dimension["default-temporal-unit"];
  return column == null
    ? null
    : { column, unit: isTimeUnit(unit) ? unit : undefined };
}
