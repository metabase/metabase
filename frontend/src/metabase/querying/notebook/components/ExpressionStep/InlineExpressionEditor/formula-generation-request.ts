import { t } from "ttag";

import { formatIdentifier } from "metabase/querying/expressions";
import * as Lib from "metabase-lib";
import type {
  GenerateCustomExpressionReference,
  GenerateCustomExpressionRequest,
} from "metabase-types/api";

const MAX_PROMPT_LENGTH = 500;
const MAX_SOURCE_LENGTH = 2000;
const MAX_COLUMNS = 200;
const MAX_NAME_LENGTH = 256;
const MAX_ERROR_MESSAGE_LENGTH = 200;

type ColumnType = NonNullable<GenerateCustomExpressionReference["type"]>;

export type FormulaGenerationRequestResult =
  | {
      status: "ok";
      request: Omit<GenerateCustomExpressionRequest, "metabot_id">;
    }
  | { status: "error"; message: string };

type FormulaGenerationRequestOptions = {
  query: Lib.Query;
  stageIndex: number;
  columns: Lib.ColumnMetadata[];
  prompt: string;
  /** The current formula, which the prompt changes. Empty for a new formula. */
  source: string;
};

/**
 * Builds the request that asks AI for a custom column formula. Columns are named the way
 * the formula references them.
 *
 * Returns an error for the user when the endpoint would reject the request.
 */
export function getFormulaGenerationRequest({
  query,
  stageIndex,
  columns,
  prompt,
  source,
}: FormulaGenerationRequestOptions): FormulaGenerationRequestResult {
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
  const tableName = getTableName(query, stageIndex);

  if (trimmedPrompt.length > MAX_PROMPT_LENGTH) {
    return {
      status: "error",
      message: t`The request is longer than ${MAX_PROMPT_LENGTH} characters.`,
    };
  }
  if (trimmedSource.length > MAX_SOURCE_LENGTH) {
    return {
      status: "error",
      message: t`AI can't change a formula longer than ${MAX_SOURCE_LENGTH} characters.`,
    };
  }
  if (databaseId == null || references.length === 0) {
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
  const isAnyNameTooLong =
    references.some(({ name }) => name.length > MAX_NAME_LENGTH) ||
    (tableName != null && tableName.length > MAX_NAME_LENGTH);
  if (isAnyNameTooLong) {
    return {
      status: "error",
      message: t`AI generation isn't available because a name is longer than ${MAX_NAME_LENGTH} characters.`,
    };
  }

  return {
    status: "ok",
    request: {
      mode: "expression",
      prompt: trimmedPrompt,
      columns: references,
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

function getTableName(query: Lib.Query, stageIndex: number): string | null {
  const tableId = Lib.primarySourceTableId(query);
  const table =
    tableId != null ? Lib.tableOrCardMetadata(query, tableId) : null;
  const name = table
    ? Lib.displayInfo(query, stageIndex, table).displayName.trim()
    : "";
  return name !== "" ? name : null;
}
