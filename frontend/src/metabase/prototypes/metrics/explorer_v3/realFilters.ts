import * as Lib from "metabase-lib";
import * as LibMetric from "metabase-lib/metric";

type RealFilter = {
  /** The column as both the question and the Explorer name it, like "Product → Category". */
  column: string;
  toClause: (dimension: LibMetric.DimensionMetadata) => LibMetric.FilterClause;
};

/**
 * The filters behind segments made with the notebook's filter picker, by the
 * text the segment's condition shows. Kept for the session, like the segments.
 */
const REAL_FILTERS = new Map<string, RealFilter>();

export const isRealFilter = (condition: string) => REAL_FILTERS.has(condition);

/** The filter's text, as a segment's condition. `applyRealFilter` turns it back into the filter. */
export function rememberFilter(
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): string {
  const condition = Lib.displayInfo(query, stageIndex, filter).displayName;
  const real = toRealFilter(query, stageIndex, filter);
  if (real) {
    REAL_FILTERS.set(condition, real);
  }
  return condition;
}

/** The definition with the filter added, unless it doesn't have the column. */
export function applyRealFilter(
  definition: LibMetric.MetricDefinition,
  condition: string,
): LibMetric.MetricDefinition {
  const real = REAL_FILTERS.get(condition);
  const dimension = LibMetric.filterableDimensions(definition).find(
    (candidate) =>
      LibMetric.displayInfo(definition, candidate).longDisplayName ===
      real?.column,
  );
  return real && dimension
    ? LibMetric.filter(definition, real.toClause(dimension))
    : definition;
}

/** Null for what the Explorer has no filter for, like a custom expression. */
function toRealFilter(
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): RealFilter | null {
  const real = (
    column: Lib.ColumnMetadata,
    toClause: RealFilter["toClause"],
  ): RealFilter => ({
    column: Lib.displayInfo(query, stageIndex, column).longDisplayName,
    toClause,
  });

  const string = Lib.stringFilterParts(query, stageIndex, filter);
  if (string) {
    const { column, ...parts } = string;
    return real(column, (dimension) =>
      LibMetric.stringFilterClause({ ...parts, dimension }),
    );
  }
  const number = Lib.numberFilterParts(query, stageIndex, filter);
  if (number) {
    const { column, ...parts } = number;
    return real(column, (dimension) =>
      LibMetric.numberFilterClause({ ...parts, dimension }),
    );
  }
  const boolean = Lib.booleanFilterParts(query, stageIndex, filter);
  if (boolean) {
    const { column, ...parts } = boolean;
    return real(column, (dimension) =>
      LibMetric.booleanFilterClause({ ...parts, dimension }),
    );
  }
  const specificDate = Lib.specificDateFilterParts(query, stageIndex, filter);
  if (specificDate) {
    const { column, ...parts } = specificDate;
    return real(column, (dimension) =>
      LibMetric.specificDateFilterClause({ ...parts, dimension }),
    );
  }
  const relativeDate = Lib.relativeDateFilterParts(query, stageIndex, filter);
  if (relativeDate) {
    const { column, ...parts } = relativeDate;
    return real(column, (dimension) =>
      LibMetric.relativeDateFilterClause({ ...parts, dimension }),
    );
  }
  const excludeDate = Lib.excludeDateFilterParts(query, stageIndex, filter);
  if (excludeDate) {
    const { column, ...parts } = excludeDate;
    return real(column, (dimension) =>
      LibMetric.excludeDateFilterClause({ ...parts, dimension }),
    );
  }
  const time = Lib.timeFilterParts(query, stageIndex, filter);
  if (time) {
    const { column, ...parts } = time;
    return real(column, (dimension) =>
      LibMetric.timeFilterClause({ ...parts, dimension }),
    );
  }
  const other = Lib.defaultFilterParts(query, stageIndex, filter);
  if (other) {
    const { column, ...parts } = other;
    return real(column, (dimension) =>
      LibMetric.defaultFilterClause({ ...parts, dimension }),
    );
  }
  return null;
}
