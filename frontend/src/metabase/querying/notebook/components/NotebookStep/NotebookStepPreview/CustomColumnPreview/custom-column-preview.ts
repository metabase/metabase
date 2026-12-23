import { isNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import type { ColumnPreviewSpec } from "./types";

export const PREVIEW_CANDIDATE_ROW_LIMIT = 200;

/**
 * The query that previews the custom columns of a stage: it returns only the primary key, the
 * input columns and the custom columns, for up to 200 rows. Null without custom columns.
 * The primary key columns come first in `inputColumns`, in metadata order, when the source
 * has a primary key.
 *
 * `query` must end at the stage's custom columns, as the step preview query does, so that
 * earlier stages, joins and filters apply.
 */
export function getCustomColumnPreview(
  query: Lib.Query,
  stageIndex: number,
): ColumnPreviewSpec | null {
  const expressions = Lib.expressions(query, stageIndex);
  if (expressions.length === 0) {
    return null;
  }

  const inputColumns = withPrimaryKeyColumns(
    query,
    stageIndex,
    getColumnsReadByExpressions(query, stageIndex, expressions),
  );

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
    type: "custom-column",
    query: previewQuery,
    stageIndex,
    inputColumns,
    calculatedColumns,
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
        !hasSameInput(query, stageIndex, part, columns);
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

/** The primary key columns first, then the read columns that aren't part of the key. */
export function withPrimaryKeyColumns(
  query: Lib.Query,
  stageIndex: number,
  readColumns: Lib.ColumnMetadata[],
) {
  const primaryKeyColumns = getPrimaryKeyColumns(query, stageIndex);
  return [
    ...primaryKeyColumns,
    ...readColumns.filter(
      (column) => !hasSameInput(query, stageIndex, column, primaryKeyColumns),
    ),
  ];
}

/**
 * `Lib.findMatchingColumn` falls back to a column of another join or bucket when there is
 * no exact match, so only the columns with the same join, foreign key and bucket can match.
 * When in doubt, both columns stay inputs.
 */
export function hasSameInput(
  query: Lib.Query,
  stageIndex: number,
  column: Lib.ColumnMetadata,
  columns: Lib.ColumnMetadata[],
) {
  const identity = getInputIdentity(query, stageIndex, column);
  const candidates = columns.filter(
    (candidate) => getInputIdentity(query, stageIndex, candidate) === identity,
  );
  return Lib.findMatchingColumn(query, stageIndex, column, candidates) !== null;
}

function getInputIdentity(
  query: Lib.Query,
  stageIndex: number,
  column: Lib.ColumnMetadata,
) {
  const options = getReferenceOptions(query, stageIndex, column);
  const bucket = Lib.temporalBucket(column) ?? Lib.binning(column);
  return JSON.stringify([
    options?.["join-alias"],
    options?.["source-field"],
    bucket && Lib.displayInfo(query, stageIndex, bucket).displayName,
  ]);
}

/**
 * Projects only the input columns and the custom columns. Explicit joins list their own
 * fields, so each join keeps only the inputs that come from it.
 */
export function withInputFields(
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
  return getReferenceOptions(query, stageIndex, column)?.["join-alias"];
}

function getReferenceOptions(
  query: Lib.Query,
  stageIndex: number,
  column: Lib.ColumnMetadata,
) {
  const [, , options] = Lib.legacyRef(query, stageIndex, column);
  return isNotNull(options) ? options : undefined;
}
