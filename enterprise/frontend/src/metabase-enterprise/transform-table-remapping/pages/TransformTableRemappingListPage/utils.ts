import type { SchemaName } from "metabase-types/api";

export function getTableLabel(schema: SchemaName, tableName: string): string {
  return `${schema}.${tableName}`;
}
