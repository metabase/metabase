import { useMemo } from "react";

import { useMetadataProvider } from "metabase/metadata-store";
import * as Lib from "metabase-lib";
import type { Card } from "metabase-types/api";

import type { ColumnSpec } from "../explorer_v3/catalog";

/** A filter of a saved metric's query: the column it reads and the rest of its text, like "≥ 100". */
export type MetricFilter = {
  column: string;
  /** "Products → Category" for a column reached through a join or a foreign key. */
  longColumn: string;
  isOwnColumn: boolean;
  rest: string;
};

const NUMBER_SYMBOLS: Partial<Record<Lib.NumberFilterOperator, string>> = {
  "=": "=",
  "!=": "≠",
  ">": ">",
  ">=": "≥",
  "<": "<",
  "<=": "≤",
  "is-null": "is empty",
  "not-null": "is not empty",
};

const STRING_SYMBOLS: Partial<Record<Lib.StringFilterOperator, string>> = {
  "=": "=",
  "!=": "≠",
  contains: "contains",
  "is-empty": "is empty",
  "not-empty": "is not empty",
};

/** The pill bar reads one value per filter, so "between" splits in two and lists of values are left out. */
function restsOf(
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): { column: Lib.ColumnMetadata; rests: string[] } | null {
  const number = Lib.numberFilterParts(query, stageIndex, filter);
  if (number) {
    const [first, second] = number.values.map(String);
    if (number.operator === "between") {
      return { column: number.column, rests: [`≥ ${first}`, `≤ ${second}`] };
    }
    const symbol = NUMBER_SYMBOLS[number.operator];
    return symbol && number.values.length <= 1
      ? {
          column: number.column,
          rests: [first == null ? symbol : `${symbol} ${first}`],
        }
      : null;
  }
  const string = Lib.stringFilterParts(query, stageIndex, filter);
  if (string) {
    const symbol = STRING_SYMBOLS[string.operator];
    const [value] = string.values;
    return symbol && string.values.length <= 1
      ? {
          column: string.column,
          rests: [value == null ? symbol : `${symbol} ${value}`],
        }
      : null;
  }
  const boolean = Lib.booleanFilterParts(query, stageIndex, filter);
  if (boolean && boolean.values.length === 1) {
    return { column: boolean.column, rests: [`= ${boolean.values[0]}`] };
  }
  return null;
}

/**
 * The filters of a saved metric's last query stage that the pill bar can show,
 * once the card's metadata is loaded. Date filters, lists of values and custom
 * expressions are left out.
 */
export function useMetricFilters(card: Card): MetricFilter[] {
  const provider = useMetadataProvider(card.database_id ?? null);
  return useMemo(() => {
    const query = Lib.fromJsQuery(provider, card.dataset_query);
    const stageIndex = -1;
    return Lib.filters(query, stageIndex).flatMap((filter) => {
      const parts = restsOf(query, stageIndex, filter);
      if (!parts) {
        return [];
      }
      const info = Lib.displayInfo(query, stageIndex, parts.column);
      return parts.rests.map((rest) => ({
        column: info.displayName,
        longColumn: info.longDisplayName,
        isOwnColumn: !info.isFromJoin && !info.isImplicitlyJoinable,
        rest,
      }));
    });
  }, [provider, card.dataset_query]);
}

/** The filters as the pill bar's text, like "Total ≥ 100", for the catalog columns of `table`. */
export function filterLabels(
  filters: MetricFilter[],
  columns: ColumnSpec[],
  table: string | undefined,
): string[] {
  return filters.flatMap((filter) => {
    const spec = columns.find(
      (candidate) =>
        candidate.table === table &&
        candidate.column.toLowerCase() === filter.column.toLowerCase() &&
        (candidate.via == null
          ? filter.isOwnColumn
          : !filter.isOwnColumn &&
            filter.longColumn
              .toLowerCase()
              .startsWith(candidate.via.toLowerCase())),
    );
    return spec ? [`${spec.label} ${filter.rest}`] : [];
  });
}
