import type { IconName } from "metabase-types/api";

import type { TablePickerTreeNodeType } from "./types";

export const TYPE_ICONS: Record<TablePickerTreeNodeType, IconName> = {
  table: "table2",
  schema: "folder",
  database: "database",
  "schema-group": "folder",
  "table-group": "table2",
};
