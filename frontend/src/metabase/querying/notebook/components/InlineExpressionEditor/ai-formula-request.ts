import { t } from "ttag";

import { formatIdentifier } from "metabase/querying/expressions";
import * as Lib from "metabase-lib";
import type { GenerateCustomExpressionReference } from "metabase-types/api";

import type { AiFormulaRequest } from "../AiFormulaGeneratorProvider";

const MAX_PROMPT_LENGTH = 500;
const MAX_SOURCE_LENGTH = 2000;
const MAX_COLUMNS = 200;
const MAX_NAME_LENGTH = 256;
const MAX_ERROR_MESSAGE_LENGTH = 200;

type ColumnType = NonNullable<GenerateCustomExpressionReference["type"]>;

export type AiFormulaRequestResult =
  | { status: "ok"; request: AiFormulaRequest }
  | { status: "error"; message: string };

type AiFormulaRequestOptions = {
  query: Lib.Query;
  stageIndex: number;
  expressionMode: Lib.ExpressionMode;
  columns: Lib.ColumnMetadata[];
  prompt: string;
  source: string;
};

/**
 * Columns, metrics and measures are named the way the formula references them. Returns an
 * error for the user when the endpoint would reject the request.
 */
export function getAiFormulaRequest({
  query,
  stageIndex,
  expressionMode,
  columns,
  prompt,
  source,
}: AiFormulaRequestOptions): AiFormulaRequestResult {
  const trimmedPrompt = prompt.trim();
  const trimmedSource = source.trim();
  const databaseId = Lib.databaseID(query);
  const references = columns.flatMap((column) => {
    const { longDisplayName } = Lib.displayInfo(query, stageIndex, column);
    return longDisplayName.trim() !== ""
      ? [
          {
            name: formatIdentifier(longDisplayName),
            type: getColumnType(column),
          },
        ]
      : [];
  });
  const isAggregation = expressionMode === "aggregation";
  const metrics = isAggregation
    ? getNamedReferences(
        Lib.availableMetrics(query, stageIndex).map(
          (metric) => Lib.displayInfo(query, stageIndex, metric).displayName,
        ),
      )
    : [];
  const measures = isAggregation
    ? getNamedReferences(
        Lib.availableMeasures(query, stageIndex).map(
          (measure) => Lib.displayInfo(query, stageIndex, measure).displayName,
        ),
      )
    : [];
  const allReferences = [...references, ...metrics, ...measures];
  const tableName = getTableName(query, stageIndex);

  if (trimmedPrompt.length > MAX_PROMPT_LENGTH) {
    return {
      status: "error",
      message: t`AI generation isn't available because the description is longer than ${MAX_PROMPT_LENGTH} characters.`,
    };
  }
  if (trimmedSource.length > MAX_SOURCE_LENGTH) {
    return {
      status: "error",
      message: t`AI can't change an expression longer than ${MAX_SOURCE_LENGTH} characters.`,
    };
  }
  if (databaseId === null || allReferences.length === 0) {
    return {
      status: "error",
      message: t`There are no columns a formula could use.`,
    };
  }
  if (references.length > MAX_COLUMNS) {
    return {
      status: "error",
      message: t`AI generation isn't available because there are more than ${MAX_COLUMNS} columns.`,
    };
  }
  if (allReferences.some(({ name }) => name.length > MAX_NAME_LENGTH)) {
    return {
      status: "error",
      message: t`AI generation isn't available because a column name is longer than ${MAX_NAME_LENGTH} characters.`,
    };
  }
  if (tableName !== null && tableName.length > MAX_NAME_LENGTH) {
    return {
      status: "error",
      message: t`AI generation isn't available because the table name is longer than ${MAX_NAME_LENGTH} characters.`,
    };
  }

  return {
    status: "ok",
    request: {
      mode: expressionMode,
      prompt: trimmedPrompt,
      columns: references,
      metrics: metrics.length > 0 ? metrics : undefined,
      measures: measures.length > 0 ? measures : undefined,
      table_name: tableName,
      source: trimmedSource !== "" ? trimmedSource : undefined,
      database_id: databaseId,
    },
  };
}

/** Caps an error message, so that a proxy's error page doesn't fill the editor. */
export function truncateErrorMessage(message: string): string {
  return message.length > MAX_ERROR_MESSAGE_LENGTH
    ? `${message.slice(0, MAX_ERROR_MESSAGE_LENGTH).trimEnd()}…`
    : message;
}

function getColumnType(column: Lib.ColumnMetadata): ColumnType | null {
  if (Lib.isBoolean(column)) {
    return "boolean";
  }
  if (Lib.isNumeric(column)) {
    return "number";
  }
  if (Lib.isTemporal(column)) {
    return "datetime";
  }
  if (Lib.isStringOrStringLike(column)) {
    return "string";
  }
  return null;
}

function getNamedReferences(
  displayNames: string[],
): GenerateCustomExpressionReference[] {
  return displayNames
    .filter((displayName) => displayName.trim() !== "")
    .map((displayName) => ({ name: formatIdentifier(displayName) }));
}

function getTableName(query: Lib.Query, stageIndex: number): string | null {
  const tableId = Lib.primarySourceTableId(query);
  const table =
    tableId !== null ? Lib.tableOrCardMetadata(query, tableId) : null;
  const name = table
    ? Lib.displayInfo(query, stageIndex, table).displayName.trim()
    : "";
  return name !== "" ? name : null;
}
