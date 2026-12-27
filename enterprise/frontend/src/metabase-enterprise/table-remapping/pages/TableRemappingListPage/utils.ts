import type { SchemaName } from "metabase-types/api";

export function getTableLabel(
  schema: SchemaName | null,
  tableName: string,
): string {
  return schema == null ? tableName : `${schema}.${tableName}`;
}
