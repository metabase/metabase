import type {
  ConformanceDeclaration,
  ConformanceDeclarationKind,
  DatabaseId,
  ListDatabaseConformanceGroupsResponse,
  SchemaId,
  SchemaName,
  Table,
} from "metabase-types/api";

import type { MemberKey } from "../GroupingModal/utils";

export type GroupingTarget = {
  kind: ConformanceDeclarationKind;
  databaseId: DatabaseId;
  /** Table ids as strings for a partitioned table, schema names for shards. */
  memberKeys: MemberKey[];
};

type Selection = {
  tables: Pick<Table, "id" | "db_id" | "schema">[];
  schemaIds: SchemaId[];
  databaseIds: DatabaseId[];
};

/** Whether the tables of the selection must load before `getGroupingTarget` can tell what the selection is. */
export function needsSelectedTables({
  tableIds,
  schemaIds,
  databaseIds,
}: {
  tableIds: unknown[];
  schemaIds: SchemaId[];
  databaseIds: DatabaseId[];
}): boolean {
  if (databaseIds.length > 0 || tableIds.length === 0) {
    return false;
  }
  return schemaIds.length === 0 ? tableIds.length >= 2 : schemaIds.length >= 2;
}

/**
 * What a selection of the table tree can be grouped as:
 * - 2 or more tables of one schema, and no schema or database: a partitioned table;
 * - 2 or more schemas of one database, and no database, and no table of another schema: shards;
 * - else nothing.
 */
export function getGroupingTarget({
  tables,
  schemaIds,
  databaseIds,
}: Selection): GroupingTarget | null {
  if (databaseIds.length > 0) {
    return null;
  }

  if (schemaIds.length === 0) {
    const [firstTable] = tables;
    const isOneSchema =
      tables.length >= 2 &&
      tables.every(
        (table) =>
          table.db_id === firstTable.db_id &&
          table.schema === firstTable.schema,
      );
    return isOneSchema
      ? {
          kind: "PARTITION",
          databaseId: firstTable.db_id,
          memberKeys: tables.map((table) => String(table.id)),
        }
      : null;
  }

  const schemas = schemaIds.map(parseSchemaId);
  if (schemas.length < 2 || schemas.some((schema) => schema == null)) {
    return null;
  }
  const validSchemas = schemas.filter((schema) => schema != null);
  const { databaseId } = validSchemas[0];
  const schemaNames = validSchemas.map((schema) => schema.schemaName);
  const isOneDatabase = validSchemas.every(
    (schema) => schema.databaseId === databaseId,
  );
  const hasOtherTables = tables.some(
    (table) =>
      table.db_id !== databaseId || !schemaNames.includes(table.schema),
  );
  return isOneDatabase && !hasOtherTables
    ? { kind: "SHARD", databaseId, memberKeys: schemaNames }
    : null;
}

/** Whether a member of the target is already in a declaration. */
export function isTargetDeclared(
  target: GroupingTarget,
  declarations: ConformanceDeclaration[],
): boolean {
  return declarations.some((declaration) =>
    target.kind === "PARTITION"
      ? declaration.table_ids.some((tableId) =>
          target.memberKeys.includes(String(tableId)),
        )
      : declaration.schemas.some((schema) =>
          target.memberKeys.includes(schema),
        ),
  );
}

/**
 * Whether every member of the target is already grouped, by sync or by hand: every table is a partition of a
 * partitioned table, or every schema is a shard. Such a selection has nothing left to group.
 */
export function isTargetGrouped(
  target: GroupingTarget,
  tables: Pick<Table, "id" | "conformance_group_id">[],
  { groups, schema_sets }: ListDatabaseConformanceGroupsResponse,
): boolean {
  if (target.kind === "SHARD") {
    const shards = new Set(schema_sets.flatMap((set) => set.schemas));
    return target.memberKeys.every((schema) => shards.has(schema));
  }
  const partitionGroupIds = new Set(
    groups.filter((group) => group.axis === "PARTITION").map(({ id }) => id),
  );
  return target.memberKeys.every((memberKey) => {
    const table = tables.find((table) => String(table.id) === memberKey);
    return (
      table?.conformance_group_id != null &&
      partitionGroupIds.has(table.conformance_group_id)
    );
  });
}

/** A schema id of the tree selection is `${databaseId}:${schemaName}`; a schema name can hold a colon. */
function parseSchemaId(
  schemaId: SchemaId,
): { databaseId: DatabaseId; schemaName: SchemaName } | null {
  const separatorIndex = schemaId.indexOf(":");
  const databaseId = Number(schemaId.slice(0, separatorIndex));
  if (separatorIndex < 0 || !Number.isInteger(databaseId)) {
    return null;
  }
  return { databaseId, schemaName: schemaId.slice(separatorIndex + 1) };
}
