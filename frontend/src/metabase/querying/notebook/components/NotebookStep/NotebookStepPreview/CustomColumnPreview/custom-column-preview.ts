import * as Lib from "metabase-lib";
import type { DatasetColumn, RowValues } from "metabase-types/api";

export const PREVIEW_CANDIDATE_ROW_LIMIT = 200;
export const PREVIEW_SHOWN_ROW_LIMIT = 10;

export type CustomColumnPreview = {
  query: Lib.Query;
  stageIndex: number;
  /** The row key comes first when the source table has one. */
  inputColumns: Lib.ColumnMetadata[];
  calculatedColumns: Lib.ColumnMetadata[];
};

export type CustomColumnPreviewData = {
  cols: DatasetColumn[];
  rows: RowValues[];
  calculatedStart: number;
};

/**
 * The query that previews the custom columns of a stage: it returns only the row key, the
 * input columns and the custom columns, for up to 200 rows. Null without custom columns.
 *
 * `query` must end at the stage's custom columns, as the step preview query does, so that
 * earlier stages, joins and filters apply.
 */
export function getCustomColumnPreview(
  query: Lib.Query,
  stageIndex: number,
): CustomColumnPreview | null {
  const expressions = Lib.expressions(query, stageIndex);
  if (expressions.length === 0) {
    return null;
  }

  const readColumns = getColumnsReadByExpressions(
    query,
    stageIndex,
    expressions,
  );
  const rowKey = getRowKeyColumn(query, stageIndex);
  const inputColumns =
    rowKey !== undefined
      ? [
          rowKey,
          ...withoutMatchingColumn(query, stageIndex, readColumns, rowKey),
        ]
      : readColumns;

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
 * The result columns in preview order (inputs, then calculated columns), and the first
 * rows to show. Result columns that the preview doesn't list are dropped.
 */
export function getCustomColumnPreviewData(
  preview: CustomColumnPreview,
  cols: DatasetColumn[],
  rows: RowValues[],
): CustomColumnPreviewData {
  const { query, stageIndex, inputColumns, calculatedColumns } = preview;
  const previewColumns = [...inputColumns, ...calculatedColumns];
  const positions = cols.map((col) => {
    const match = Lib.findMatchingColumn(
      query,
      stageIndex,
      Lib.fromLegacyColumn(query, stageIndex, col),
      previewColumns,
    );
    return match !== null ? previewColumns.indexOf(match) : -1;
  });
  const colIndexes = cols
    .map((_, index) => index)
    .filter((index) => positions[index] >= 0)
    .sort((a, b) => positions[a] - positions[b]);

  return {
    cols: colIndexes.map((index) => cols[index]),
    rows: rows
      .slice(0, PREVIEW_SHOWN_ROW_LIMIT)
      .map((row) => colIndexes.map((index) => row[index])),
    calculatedStart: colIndexes.filter(
      (index) => positions[index] < inputColumns.length,
    ).length,
  };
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

function getRowKeyColumn(query: Lib.Query, stageIndex: number) {
  return Lib.fieldableColumns(query, stageIndex).find((column) =>
    Lib.isPrimaryKey(column),
  );
}

function withoutMatchingColumn(
  query: Lib.Query,
  stageIndex: number,
  columns: Lib.ColumnMetadata[],
  column: Lib.ColumnMetadata,
) {
  const match = Lib.findMatchingColumn(query, stageIndex, column, columns);
  return columns.filter((candidate) => candidate !== match);
}

/**
 * Projects only the input columns, besides the custom columns that every projection
 * keeps. Explicit joins list their own fields, so each join keeps only its inputs.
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
      const joinColumns = Lib.joinableColumns(query, stageIndex, join);
      const joinInputs = joinedInputs
        .map((column) =>
          Lib.findMatchingColumn(query, stageIndex, column, joinColumns),
        )
        .filter((column) => column !== null);
      return Lib.replaceClause(
        query,
        stageIndex,
        join,
        Lib.withJoinFields(join, joinInputs.length > 0 ? joinInputs : "none"),
      );
    },
    query,
  );

  // `with-fields` adds the custom columns, so a stage without inputs returns only those.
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
