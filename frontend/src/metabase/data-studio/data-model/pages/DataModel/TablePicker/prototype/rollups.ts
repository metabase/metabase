// PROTOTYPE: rolls table values up onto their schema and database rows.
import { useMemo } from "react";

import { useListTablesQuery } from "metabase/api/table";
import { UNNAMED_SCHEMA_NAME } from "metabase-lib/v1/metadata/utils/schema";
import type { Table, TableDataLayer, UserId } from "metabase-types/api";

import type { RootNode } from "../types";
import { toKey } from "../utils";

export interface RollupOwner {
  key: string;
  name: string;
  tableCount: number;
}

export interface Rollup {
  tableCount: number;
  /** Most tables first */
  owners: RollupOwner[];
  unownedCount: number;
  layers: Record<TableDataLayer, number>;
  /** `null` when no table below reports a row count */
  rowCount: number | null;
  /** How many of the tables below report a row count */
  rowCountTables: number;
  publishedCount: number;
}

interface OwnerTally {
  userId: UserId | null;
  email: string | null;
  tableCount: number;
}

interface Tally {
  tableCount: number;
  owners: Map<string, OwnerTally>;
  unownedCount: number;
  layers: Record<TableDataLayer, number>;
  rowCount: number;
  rowCountTables: number;
  publishedCount: number;
}

type TallyIndex = Map<string, Tally>;

function createTally(): Tally {
  return {
    tableCount: 0,
    owners: new Map(),
    unownedCount: 0,
    layers: { hidden: 0, internal: 0, final: 0 },
    rowCount: 0,
    rowCountTables: 0,
    publishedCount: 0,
  };
}

function addOwner(tally: Tally, key: string, owner: OwnerTally) {
  const existing = tally.owners.get(key);
  if (existing) {
    existing.tableCount += owner.tableCount;
  } else {
    tally.owners.set(key, { ...owner });
  }
}

function addTable(tally: Tally, table: Table) {
  tally.tableCount += 1;

  if (table.owner_user_id != null) {
    addOwner(tally, `user:${table.owner_user_id}`, {
      userId: table.owner_user_id,
      email: table.owner_email,
      tableCount: 1,
    });
  } else if (table.owner_email) {
    addOwner(tally, `email:${table.owner_email}`, {
      userId: null,
      email: table.owner_email,
      tableCount: 1,
    });
  } else {
    tally.unownedCount += 1;
  }

  if (table.data_layer != null) {
    tally.layers[table.data_layer] += 1;
  }
  if (table.estimated_row_count != null) {
    tally.rowCount += table.estimated_row_count;
    tally.rowCountTables += 1;
  }
  if (table.collection != null) {
    tally.publishedCount += 1;
  }
}

function addTally(target: Tally, source: Tally) {
  target.tableCount += source.tableCount;
  source.owners.forEach((owner, key) => addOwner(target, key, owner));
  target.unownedCount += source.unownedCount;
  target.layers.hidden += source.layers.hidden;
  target.layers.internal += source.layers.internal;
  target.layers.final += source.layers.final;
  target.rowCount += source.rowCount;
  target.rowCountTables += source.rowCountTables;
  target.publishedCount += source.publishedCount;
}

/** Tallies for every database and schema, keyed like the tree's nodes. */
function buildTallyIndex(tables: Table[]): TallyIndex {
  const index: TallyIndex = new Map();
  const add = (key: string, table: Table) => {
    let tally = index.get(key);
    if (!tally) {
      tally = createTally();
      index.set(key, tally);
    }
    addTable(tally, table);
  };

  for (const table of tables) {
    const databaseId = table.db_id;
    const schemaName = table.schema ?? UNNAMED_SCHEMA_NAME;
    add(toKey({ databaseId }), table);
    add(toKey({ databaseId, schemaName }), table);
  }
  return index;
}

function toRollup(tally: Tally, ownerNameById: Map<UserId, string>): Rollup {
  const owners = Array.from(tally.owners, ([key, owner]) => ({
    key,
    name:
      (owner.userId != null ? ownerNameById.get(owner.userId) : undefined) ??
      owner.email ??
      String(owner.userId),
    tableCount: owner.tableCount,
  })).sort(
    (a, b) => b.tableCount - a.tableCount || a.name.localeCompare(b.name),
  );

  return {
    tableCount: tally.tableCount,
    owners,
    unownedCount: tally.unownedCount,
    layers: tally.layers,
    rowCount: tally.rowCountTables > 0 ? tally.rowCount : null,
    rowCountTables: tally.rowCountTables,
    publishedCount: tally.publishedCount,
  };
}

/**
 * Rollups keyed by node key. A node is missing while its tables are unknown:
 * its children haven't been loaded and the instance-wide table list is still
 * loading.
 */
export function buildRollups(
  tree: RootNode,
  index: TallyIndex | undefined,
  ownerNameById: Map<UserId, string>,
): Map<string, Rollup> {
  const rollups = new Map<string, Rollup>();

  // Children that are in the tree win over the index, so a rollup always
  // agrees with the rows shown below it (search results are a subset)
  const lookup = (key: string) =>
    index ? (index.get(key) ?? createTally()) : undefined;

  for (const database of tree.children) {
    const schemas: Tally[] = [];
    for (const schema of database.children) {
      let tally: Tally | undefined;
      if (schema.children.length > 0) {
        tally = createTally();
        for (const { table } of schema.children) {
          if (table) {
            addTable(tally, table);
          }
        }
      } else {
        tally = lookup(schema.key);
      }
      if (tally) {
        schemas.push(tally);
        rollups.set(schema.key, toRollup(tally, ownerNameById));
      }
    }

    let databaseTally: Tally | undefined;
    if (schemas.length > 0 && schemas.length === database.children.length) {
      databaseTally = createTally();
      for (const tally of schemas) {
        addTally(databaseTally, tally);
      }
    } else {
      databaseTally = lookup(database.key);
    }
    if (databaseTally) {
      rollups.set(database.key, toRollup(databaseTally, ownerNameById));
    }
  }

  return rollups;
}

export function useRollups(
  tree: RootNode,
  ownerNameById: Map<UserId, string>,
): Map<string, Rollup> {
  // The tree loads a schema's tables only once it's expanded; the instance-wide
  // list fills in the rows that haven't been opened yet
  const { data: tables, isError } = useListTablesQuery();

  const index = useMemo(() => {
    if (tables) {
      return buildTallyIndex(tables);
    }
    return isError ? new Map<string, Tally>() : undefined;
  }, [tables, isError]);

  return useMemo(
    () => buildRollups(tree, index, ownerNameById),
    [tree, index, ownerNameById],
  );
}
