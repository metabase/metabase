import * as Lib from "metabase-lib";

import { getPrimaryKeyColumns, withInputFields } from "./custom-column-preview";
import type { FilterPreviewSpec } from "./types";

export const FILTER_PREVIEW_CANDIDATE_ROW_LIMIT = 100;

/**
 * The queries that preview the filters of a stage. Each filter becomes a true/false column
 * after the primary key and the columns that the filters read. The matches query keeps the
 * stage's filters, and the excluded query keeps the rows where a filter is false or empty.
 *
 * Null without filters, with a segment, when the database has no custom columns, or when
 * an outcome column can't be found.
 * `query` must end at the stage's filters, as the step preview query does.
 */
export function getFilterPreview(
  query: Lib.Query,
  stageIndex: number,
): FilterPreviewSpec | null {
  const filters = Lib.filters(query, stageIndex);
  const canPreview =
    filters.length > 0 &&
    supportsCustomColumns(query) &&
    !filters.some((filter) =>
      usesSegment(Lib.expressionParts(query, stageIndex, filter)),
    );
  const unfilteredQuery = canPreview
    ? Lib.previewQuery(query, stageIndex, "expressions", null)
    : null;
  if (unfilteredQuery === null) {
    return null;
  }

  const usedNames = new Set(
    Lib.expressions(unfilteredQuery, stageIndex).map(
      (expression) =>
        Lib.displayInfo(unfilteredQuery, stageIndex, expression).displayName,
    ),
  );
  // a driver can reject a filter name as a column alias (MongoDB rejects a dot), so the
  // outcome columns get plain names, and the filter names only title the headers
  const outcomeNames = filters.map((_, index) =>
    getUniqueName(`filter_outcome_${index + 1}`, usedNames),
  );
  const queryWithOutcomes = filters.reduce((nextQuery, filter, index) => {
    const name = outcomeNames[index];
    return Lib.expression(
      nextQuery,
      stageIndex,
      name,
      Lib.expressionClause(Lib.expressionParts(query, stageIndex, filter)),
    );
  }, unfilteredQuery);

  const primaryKeyColumns = getPrimaryKeyColumns(query, stageIndex);
  const inputColumns = [
    ...primaryKeyColumns,
    ...getColumnsReadByFilters(query, stageIndex, filters).filter(
      (column) =>
        Lib.findMatchingColumn(query, stageIndex, column, primaryKeyColumns) ===
        null,
    ),
  ];
  const projectedQuery = withInputFields(
    queryWithOutcomes,
    stageIndex,
    inputColumns,
  );
  const calculatedColumns = getOutcomeColumns(
    projectedQuery,
    stageIndex,
    outcomeNames,
    Lib.returnedColumns(projectedQuery, stageIndex),
  );
  const outcomeFilterColumns = getOutcomeColumns(
    projectedQuery,
    stageIndex,
    outcomeNames,
    Lib.filterableColumns(projectedQuery, stageIndex),
  );

  const hasEveryOutcome =
    calculatedColumns.length === filters.length &&
    outcomeFilterColumns.length === filters.length;
  if (!hasEveryOutcome) {
    return null;
  }

  const matchesQuery = filters.reduce(
    (nextQuery, filter) => Lib.filter(nextQuery, stageIndex, filter),
    projectedQuery,
  );
  // a filter keeps only the rows where it is true, so an empty outcome is excluded too
  const excludedQuery = Lib.filter(
    projectedQuery,
    stageIndex,
    Lib.expressionClause(
      "or",
      outcomeFilterColumns.flatMap((column) => [
        Lib.expressionClause("=", [column, false]),
        Lib.expressionClause("is-null", [column]),
      ]),
    ),
  );

  return {
    type: "filter",
    query: withCandidateLimit(matchesQuery, stageIndex),
    excludedQuery: withCandidateLimit(excludedQuery, stageIndex),
    stageIndex,
    inputColumns,
    calculatedColumns,
    columnTitles: new Map(
      calculatedColumns.map((column, index) => [
        column,
        Lib.displayInfo(query, stageIndex, filters[index]).displayName,
      ]),
    ),
  };
}

function supportsCustomColumns(query: Lib.Query) {
  return (
    Lib.databaseDisplayInfo(query)?.features.includes("expressions") ?? false
  );
}

function usesSegment(part: Lib.ExpressionParts | Lib.ExpressionArg): boolean {
  if (Lib.isSegmentMetadata(part)) {
    return true;
  }
  return Lib.isExpressionParts(part) && part.args.some(usesSegment);
}

function getUniqueName(name: string, usedNames: Set<string>) {
  let uniqueName = name;
  for (let suffix = 2; usedNames.has(uniqueName); suffix++) {
    uniqueName = `${name}_${suffix}`;
  }
  usedNames.add(uniqueName);
  return uniqueName;
}

/** The outcome columns among `columns`, in filter order. */
function getOutcomeColumns(
  query: Lib.Query,
  stageIndex: number,
  outcomeNames: string[],
  columns: Lib.ColumnMetadata[],
) {
  const expressionColumns = columns.filter(
    (column) => Lib.displayInfo(query, stageIndex, column).isCalculated,
  );
  return outcomeNames.flatMap((name) =>
    expressionColumns.filter(
      (column) =>
        Lib.displayInfo(query, stageIndex, column).displayName === name,
    ),
  );
}

/**
 * The columns that the filters read, in the order they first appear. A custom column comes
 * after the columns that it reads, so that the rows show how its value is calculated.
 */
function getColumnsReadByFilters(
  query: Lib.Query,
  stageIndex: number,
  filters: Lib.FilterClause[],
) {
  const expressionsByName = new Map(
    Lib.expressions(query, stageIndex).map((expression) => [
      Lib.displayInfo(query, stageIndex, expression).displayName,
      expression,
    ]),
  );
  const visitedExpressionNames = new Set<string>();
  const columns: Lib.ColumnMetadata[] = [];
  const visit = (part: Lib.ExpressionParts | Lib.ExpressionArg) => {
    if (Lib.isExpressionParts(part)) {
      part.args.forEach(visit);
      return;
    }
    if (!Lib.isColumnMetadata(part)) {
      return;
    }
    const { isCalculated, displayName: name } = Lib.displayInfo(
      query,
      stageIndex,
      part,
    );
    const expression = isCalculated ? expressionsByName.get(name) : undefined;
    if (expression !== undefined) {
      if (!visitedExpressionNames.has(name)) {
        visitedExpressionNames.add(name);
        visit(Lib.expressionParts(query, stageIndex, expression));
        columns.push(part);
      }
    } else if (
      Lib.findMatchingColumn(query, stageIndex, part, columns) === null
    ) {
      columns.push(part);
    }
  };
  filters.forEach((filter) =>
    visit(Lib.expressionParts(query, stageIndex, filter)),
  );
  return columns;
}

function withCandidateLimit(query: Lib.Query, stageIndex: number) {
  return Lib.limit(query, stageIndex, FILTER_PREVIEW_CANDIDATE_ROW_LIMIT);
}
