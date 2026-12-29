import { P, isMatching } from "ts-pattern";

import type { CardQueryMetadata, DatabaseId } from "metabase-types/api";

const ENTITIES_PATTERN = P.array({ id: P.number });

const METADATA_PATTERN = {
  databases: ENTITIES_PATTERN,
  tables: P.array({ id: P.number, fields: ENTITIES_PATTERN }),
  fields: ENTITIES_PATTERN,
  cards: ENTITIES_PATTERN,
};

const GROUP_BY_PATTERN = { column: P.string, unit: P.string };

const ITEM_PATTERN = P.union(
  {
    key: P.string,
    table_id: P.number,
    mode: "aggregation",
    formula: P.string,
    group_by: GROUP_BY_PATTERN,
  },
  {
    key: P.string,
    table_id: P.number,
    mode: P.union("expression", "filter"),
    formula: P.string,
  },
);

export type GroupBy = P.infer<typeof GROUP_BY_PATTERN>;

export type CompilerItem = P.infer<typeof ITEM_PATTERN>;

export type CompilerRequest = {
  metadata: CardQueryMetadata;
  database_id: DatabaseId;
  items: CompilerItem[];
};

// The API types describe the entities. This only tells a query_metadata response from other JSON.
function isQueryMetadata(value: unknown): value is CardQueryMetadata {
  return isMatching(METADATA_PATTERN, value);
}

function parseItem(item: unknown, index: number): CompilerItem {
  if (!isMatching(ITEM_PATTERN, item)) {
    throw new Error(`Invalid item at index ${index}: ${JSON.stringify(item)}`);
  }
  return item;
}

/** Reads a request from JSON. Throws an error that says which part is invalid. */
export function parseRequest(json: string): CompilerRequest {
  const request: unknown = JSON.parse(json);
  if (
    !isMatching(
      { metadata: P._, database_id: P.number, items: P.array(P._) },
      request,
    )
  ) {
    throw new Error("Expected an object with metadata, database_id and items");
  }
  const { metadata, database_id, items } = request;
  if (!isQueryMetadata(metadata)) {
    throw new Error("The metadata is not a query_metadata response");
  }
  return { metadata, database_id, items: items.map(parseItem) };
}
