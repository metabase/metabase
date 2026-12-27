import type { DatabaseId } from "./database";
import type { SchemaName } from "./table";
import type { UserId, UserInfo } from "./user";

export type TableRemappingId = number;

export type TableRemappingCreator = Pick<
  UserInfo,
  "id" | "email" | "first_name" | "last_name" | "common_name"
>;

export type TableRemapping = {
  id: TableRemappingId;
  database_id: DatabaseId;
  /** Null for a database without schemas. */
  from_schema: SchemaName | null;
  from_table_name: string;
  /** Null for a database without schemas. */
  to_schema: SchemaName | null;
  to_table_name: string;
  creator_id?: UserId | null;
  created_at: string;
  updated_at: string;

  // hydrated
  creator?: TableRemappingCreator | null;
};

export type CreateTableRemappingRequest = Pick<
  TableRemapping,
  | "database_id"
  | "from_schema"
  | "from_table_name"
  | "to_schema"
  | "to_table_name"
>;
