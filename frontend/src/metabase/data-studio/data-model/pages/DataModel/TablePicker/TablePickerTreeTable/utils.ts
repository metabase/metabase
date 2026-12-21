import {
  type OwnerIdentity,
  countOwners,
} from "metabase/common/data-studio/utils/owners";
import { UNNAMED_SCHEMA_NAME } from "metabase-lib/v1/metadata/utils/schema";
import type { TableSummary, UserId } from "metabase-types/api";

import type { DatabaseNode, NodeKey, RootNode, SchemaNode } from "../types";
import { toKey } from "../utils";

import type { RollupState, TableListState, TablesRollup } from "./types";

type TablesBelow =
  | { status: "loading" }
  | { status: "unavailable" }
  | { status: "loaded"; tables: TableSummary[] };

/**
 * The owner a table row shows: the user's name when the user list has it,
 * otherwise the owner's email. `null` when neither is known.
 */
export function getTableOwner(
  table: Pick<TableSummary, "owner_user_id" | "owner_email">,
  ownerNameById: Map<UserId, string>,
): OwnerIdentity | null {
  const { owner_user_id, owner_email } = table;
  const ownerName =
    owner_user_id != null ? ownerNameById.get(owner_user_id) : undefined;
  if (owner_user_id != null && ownerName != null) {
    return { key: `user:${owner_user_id}`, name: ownerName };
  }
  if (owner_email) {
    return { key: `email:${owner_email}`, name: owner_email };
  }
  return null;
}

export function summarizeTables(
  tables: TableSummary[],
  getOwner: (table: TableSummary) => OwnerIdentity | null,
): TablesRollup {
  const layerCounts = { hidden: 0, internal: 0, final: 0 };
  let rowCount = 0;
  let rowCountTableCount = 0;
  let publishedCount = 0;

  for (const table of tables) {
    if (table.data_layer != null) {
      layerCounts[table.data_layer] += 1;
    }
    if (table.estimated_row_count != null) {
      rowCount += table.estimated_row_count;
      rowCountTableCount += 1;
    }
    if (table.collection != null) {
      publishedCount += 1;
    }
  }

  return {
    tableCount: tables.length,
    ownerCounts: countOwners(tables, getOwner),
    layerCounts,
    rowCount: rowCountTableCount > 0 ? rowCount : null,
    rowCountTableCount,
    publishedCount,
  };
}

/** Groups the tables of a table list under the keys of their database and schema nodes. */
export function groupTablesByNodeKey(
  tables: TableSummary[],
): Map<NodeKey, TableSummary[]> {
  const tablesByNodeKey = new Map<NodeKey, TableSummary[]>();
  const add = (key: NodeKey, table: TableSummary) => {
    const group = tablesByNodeKey.get(key);
    if (group) {
      group.push(table);
    } else {
      tablesByNodeKey.set(key, [table]);
    }
  };

  for (const table of tables) {
    const databaseId = table.db_id;
    const schemaName = table.schema ?? UNNAMED_SCHEMA_NAME;
    add(toKey({ databaseId }), table);
    add(toKey({ databaseId, schemaName }), table);
  }
  return tablesByNodeKey;
}

/** Whether the tree knows the children of a database or schema node. */
function hasLoadedChildren(node: DatabaseNode | SchemaNode): boolean {
  return node.loaded === true || node.children.length > 0;
}

/** Whether some database or schema row of the tree needs the table list for its rollup. */
export function needsTableList(tree: RootNode): boolean {
  return tree.children.some(
    (database) =>
      !hasLoadedChildren(database) ||
      database.children.some((schema) => !hasLoadedChildren(schema)),
  );
}

function getListedTables(key: NodeKey, list: TableListState): TablesBelow {
  if (list.status !== "loaded") {
    return list;
  }
  return { status: "loaded", tables: list.tablesByNodeKey.get(key) ?? [] };
}

function getSchemaTables(schema: SchemaNode, list: TableListState) {
  if (!hasLoadedChildren(schema)) {
    return getListedTables(schema.key, list);
  }
  const tables = schema.children.flatMap(({ table }) => (table ? [table] : []));
  return { status: "loaded", tables } satisfies TablesBelow;
}

function getDatabaseTables(
  database: DatabaseNode,
  schemaTables: TablesBelow[],
  list: TableListState,
): TablesBelow {
  if (!hasLoadedChildren(database)) {
    return getListedTables(database.key, list);
  }
  const tables: TableSummary[] = [];
  for (const below of schemaTables) {
    if (below.status !== "loaded") {
      // A total over some of the schemas would be wrong, so use the list's
      // total for the database, which is unknown when the list is
      return getListedTables(database.key, list);
    }
    tables.push(...below.tables);
  }
  return { status: "loaded", tables };
}

/**
 * The rollup state of every database and schema row. A row whose tables are
 * in the tree rolls those up, so its values agree with the rows shown below
 * it, which in search results are only the matching tables. Other rows use the
 * table list.
 */
export function getRollupStates(
  tree: RootNode,
  list: TableListState,
  getOwner: (table: TableSummary) => OwnerIdentity | null,
): Map<NodeKey, RollupState> {
  const states = new Map<NodeKey, RollupState>();
  const toState = (below: TablesBelow): RollupState =>
    below.status === "loaded"
      ? { status: "loaded", rollup: summarizeTables(below.tables, getOwner) }
      : below;

  for (const database of tree.children) {
    const schemaTables = database.children.map((schema) => {
      const below = getSchemaTables(schema, list);
      states.set(schema.key, toState(below));
      return below;
    });
    states.set(
      database.key,
      toState(getDatabaseTables(database, schemaTables, list)),
    );
  }
  return states;
}
