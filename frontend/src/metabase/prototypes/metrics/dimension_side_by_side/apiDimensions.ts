import {
  isBoolean,
  isCountry,
  isDate,
  isNumeric,
  isState,
  isTypeFK,
  isTypePK,
} from "metabase-lib/v1/types/utils/isa";
import type { MetricDimension } from "metabase-types/api";

import type { Kind } from "../explorer_v3/catalog";
import type { Dimension } from "../explorer_v3/dimensions";

function kindOf(dimension: MetricDimension): Kind {
  if (isCountry(dimension)) {
    return "country";
  }
  if (isState(dimension)) {
    return "state";
  }
  if (isDate(dimension)) {
    return "date";
  }
  if (isBoolean(dimension)) {
    return "boolean";
  }
  return isNumeric(dimension) ? "number" : "string";
}

/**
 * A measure's dimensions from the API, as the mapping reads them: its table's
 * columns, then the ones reached through a foreign key. Keys are left out,
 * nobody breaks out by them.
 */
export const toMappingDimensions = (
  dimensions: MetricDimension[] = [],
): Dimension[] =>
  dimensions
    .filter(
      ({ semantic_type }) =>
        !isTypePK(semantic_type) && !isTypeFK(semantic_type),
    )
    .map((dimension) => {
      const { id, display_name: column, group, sources } = dimension;
      const via = group?.type === "connection" ? group.display_name : undefined;
      const label = via ? `${via} → ${column}` : column;
      const kind = kindOf(dimension);
      const field = String(sources?.[0]?.["field-id"] ?? id);
      const table = group?.display_name ?? "";
      return {
        id,
        label,
        kind,
        tier: "field",
        columns: [{ label, table, column, via, kind, field }],
      };
    });
