import type { IconName } from "metabase-types/api";

import type { FlatItemType } from "./types";

export const CHILD_TYPES = {
  database: "schema",
  schema: "table",
  table: null,
} as const;

export const TYPE_ICONS: Record<FlatItemType, IconName> = {
  table: "table2",
  schema: "folder_database",
  database: "database",
  "schema-group": "folder_database",
  "table-group": "table2",
};
