import type { DatabaseId } from "./database";
import type { SchemaName } from "./table";
import type { UserId, UserInfo } from "./user";

export type TransformTableRemappingId = number;

export type TransformTableRemappingCreator = Pick<
  UserInfo,
  "id" | "email" | "first_name" | "last_name" | "common_name"
>;

export type TransformTableRemapping = {
  id: TransformTableRemappingId;
  database_id: DatabaseId;
  from_schema: SchemaName;
  from_table_name: string;
  to_schema: SchemaName;
  to_table_name: string;
  creator_id?: UserId | null;
  created_at: string;
  updated_at: string;

  // hydrated
  creator?: TransformTableRemappingCreator | null;
};
