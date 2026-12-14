import { isNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { DatasetColumn, RowValues } from "metabase-types/api";

import { PREVIEW_ROWS_LIMIT } from "../constants";

import { sampleRowIndexes } from "./sample-rows";

export const PREVIEW_CANDIDATE_ROW_LIMIT = 200;

export type CustomColumnPreviewSpec = {
  query: Lib.Query;
  stageIndex: number;
  /** The primary key columns come first, in metadata order, when the source has a primary key. */
  inputColumns: Lib.ColumnMetadata[];
  calculatedColumns: Lib.ColumnMetadata[];
};

export type CustomColumnPreviewData = {
  cols: DatasetColumn[];
  rows: RowValues[];
  calculatedStart: number;
};

/**
 * The query that previews the custom columns of a stage: it returns only the primary key, the
 * input columns and the custom columns, for up to 200 rows. Null without custom columns.
 *
 * `query` must end at the stage's custom columns, as the step preview query does, so that
 * earlier stages, joins and filters apply.
 */
export function getCustomColumnPreview(
  query: Lib.Query,
  stageIndex: number,
): CustomColumnPreviewSpec | null {
  const expressions = Lib.expressions(query, stageIndex);
  if (expressions.length === 0) {
    return null;
  }

  const readColumns = getColumnsReadByExpressions(
    query,
    stageIndex,
    expressions,
  );
  const primaryKeyColumns = getPrimaryKeyColumns(query, stageIndex);
  const inputColumns = [
    ...primaryKeyColumns,
    ...readColumns.filter(
      (column) =>
        Lib.findMatchingColumn(query, stageIndex, column, primaryKeyColumns) ===
        null,
    ),
  ];

  const previewQuery = Lib.limit(
    withInputFields(query, stageIndex, inputColumns),
    stageIndex,
    PREVIEW_CANDIDATE_ROW_LIMIT,
  );
  const calculatedColumns = Lib.returnedColumns(
    previewQuery,
    stageIndex,
  ).filter(
    (column) => Lib.displayInfo(previewQuery, stageIndex, column).isCalculated,
  );

  return {
    query: previewQuery,
    stageIndex,
    inputColumns,
    calculatedColumns,
  };
}

/**
 * The result columns in preview order (inputs, then calculated columns), and a sample of
 * rows that shows as many different calculated values as it can. Result columns that the
 * preview doesn't list are dropped.
 *
 * Null when a calculated column is missing from the result, because the rows can't
 * explain the custom columns then.
 */
export function getCustomColumnPreviewData(
  preview: CustomColumnPreviewSpec,
  cols: DatasetColumn[],
  rows: RowValues[],
): CustomColumnPreviewData | null {
  const { query, stageIndex, inputColumns, calculatedColumns } = preview;
  const previewColumns = [...inputColumns, ...calculatedColumns];
  const positions = cols.map((col) =>
    findPreviewColumnIndex(query, stageIndex, col, previewColumns),
  );
  const colIndexes = cols
    .map((_, index) => index)
    .filter(
      (index) =>
        positions[index] >= 0 && positions.indexOf(positions[index]) === index,
    )
    .sort((a, b) => positions[a] - positions[b]);
  const calculatedStart = colIndexes.filter(
    (index) => positions[index] < inputColumns.length,
  ).length;
  if (colIndexes.length - calculatedStart < calculatedColumns.length) {
    return null;
  }

  const previewRows = rows.map((row) => colIndexes.map((index) => row[index]));
  const shownIndexes = sampleRowIndexes(
    previewRows,
    calculatedStart,
    PREVIEW_ROWS_LIMIT,
  );

  return {
    cols: colIndexes.map((index) => cols[index]),
    rows: shownIndexes.map((index) => previewRows[index]),
    calculatedStart,
  };
}

function findPreviewColumnIndex(
  query: Lib.Query,
  stageIndex: number,
  col: DatasetColumn,
  previewColumns: Lib.ColumnMetadata[],
) {
  // a result column can have a ref that the stage can't resolve, like an aggregation ref
  // in a stage without aggregations
  try {
    const match = Lib.findMatchingColumn(
      query,
      stageIndex,
      Lib.fromLegacyColumn(query, stageIndex, col),
      previewColumns,
    );
    return match !== null ? previewColumns.indexOf(match) : -1;
  } catch {
    return -1;
  }
}

/**
 * The columns that the custom columns read, in the order they first appear. A custom
 * column that reads another one of the stage is covered by reading that one's inputs too,
 * because all custom columns of the stage are visited.
 */
function getColumnsReadByExpressions(
  query: Lib.Query,
  stageIndex: number,
  expressions: Lib.ExpressionClause[],
) {
  const columns: Lib.ColumnMetadata[] = [];
  const visit = (part: Lib.ExpressionParts | Lib.ExpressionArg) => {
    if (Lib.isColumnMetadata(part)) {
      const isInput =
        !Lib.displayInfo(query, stageIndex, part).isCalculated &&
        Lib.findMatchingColumn(query, stageIndex, part, columns) === null;
      if (isInput) {
        columns.push(part);
      }
    } else if (Lib.isExpressionParts(part)) {
      part.args.forEach(visit);
    }
  };
  expressions.forEach((expression) =>
    visit(Lib.expressionParts(query, stageIndex, expression)),
  );
  return columns;
}

/** All the primary key columns, because a key can span several columns. */
function getPrimaryKeyColumns(query: Lib.Query, stageIndex: number) {
  return Lib.fieldableColumns(query, stageIndex).filter((column) =>
    Lib.isPrimaryKey(column),
  );
}

/**
 * Projects only the input columns and the custom columns. Explicit joins list their own
 * fields, so each join keeps only the inputs that come from it.
 */
function withInputFields(
  query: Lib.Query,
  stageIndex: number,
  inputColumns: Lib.ColumnMetadata[],
) {
  const joinedInputs: Lib.ColumnMetadata[] = [];
  const stageInputs: Lib.ColumnMetadata[] = [];
  inputColumns.forEach((column) => {
    const { isFromJoin } = Lib.displayInfo(query, stageIndex, column);
    (isFromJoin ? joinedInputs : stageInputs).push(column);
  });

  const queryWithJoinFields = Lib.joins(query, stageIndex).reduce(
    (query, join) => {
      const joinAlias = Lib.displayInfo(query, stageIndex, join).name;
      const joinInputs = joinedInputs.filter(
        (column) => getJoinAlias(query, stageIndex, column) === joinAlias,
      );
      return Lib.replaceClause(
        query,
        stageIndex,
        join,
        Lib.withJoinFields(join, joinInputs.length > 0 ? joinInputs : "none"),
      );
    },
    query,
  );

  // an empty list removes the projection and returns every column, so the custom columns
  // are listed too
  const expressionColumns = Lib.visibleColumns(
    queryWithJoinFields,
    stageIndex,
  ).filter(
    (column) =>
      Lib.displayInfo(queryWithJoinFields, stageIndex, column).isCalculated,
  );
  return Lib.withFields(queryWithJoinFields, stageIndex, [
    ...stageInputs,
    ...expressionColumns,
  ]);
}

function getJoinAlias(
  query: Lib.Query,
  stageIndex: number,
  column: Lib.ColumnMetadata,
) {
  const [, , options] = Lib.legacyRef(query, stageIndex, column);
  return isNotNull(options) && "join-alias" in options
    ? options["join-alias"]
    : undefined;
}
