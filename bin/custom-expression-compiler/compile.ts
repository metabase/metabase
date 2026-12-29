import { compileFormula } from "metabase/querying/expressions";
import * as Lib from "metabase-lib";
import type { Database, OpaqueDatasetQuery } from "metabase-types/api";

import { toJsMetadata } from "./metadata";
import { STAGE_INDEX, createProbeQuery, createTableQuery } from "./probe";
import type { CompilerItem, CompilerRequest } from "./request";

type CompilerResult =
  | { key: string; ok: true; query: OpaqueDatasetQuery; node_count: number }
  | { key: string; ok: false; error: string };

export type CompilerResponse = { items: CompilerResult[] };

/** Counts the functions, operators, references and literals of a compiled formula. */
function countNodes(node: Lib.ExpressionParts | Lib.ExpressionArg): number {
  // a "value" wraps a literal that is too big for a number
  if (!Lib.isExpressionParts(node) || node.operator === "value") {
    return 1;
  }
  return node.args.reduce<number>((count, arg) => count + countNodes(arg), 1);
}

/**
 * Compiles one formula. A formula that the app rejects gives a result with the app's error. An item that
 * doesn't fit the metadata, such as an unknown table, throws.
 */
export function compileItem(
  provider: Lib.MetadataProvider,
  database: Database,
  item: CompilerItem,
): CompilerResult {
  const { key, table_id, mode, formula } = item;
  const tableQuery = createTableQuery(provider, table_id);
  const { error, expressionParts, expressionClause } = compileFormula({
    source: formula,
    expressionMode: mode,
    query: tableQuery,
    stageIndex: STAGE_INDEX,
    database,
  });
  if (error != null) {
    return { key, ok: false, error: error.message };
  }
  const query = createProbeQuery(tableQuery, item, expressionClause);
  return {
    key,
    ok: true,
    query: Lib.toJsQuery(query),
    node_count: countNodes(expressionParts),
  };
}

/** Compiles every formula of the request, in order. */
export function compileItems({
  metadata,
  database_id,
  items,
}: CompilerRequest): CompilerResponse {
  const database = metadata.databases.find(({ id }) => id === database_id);
  if (database == null) {
    throw new Error(`The metadata has no database ${database_id}`);
  }
  const provider = Lib.metadataProvider(database_id, toJsMetadata(metadata));
  return { items: items.map((item) => compileItem(provider, database, item)) };
}
