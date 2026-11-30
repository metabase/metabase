import type { ComponentType } from "react";

import type {
  ConformanceGroupId,
  DatabaseId,
  Field,
  SchemaId,
  SchemaName,
  Table,
  TableConformanceGroupSummary,
  TableId,
} from "metabase-types/api";

import { PluginPlaceholder } from "../components/PluginPlaceholder";
import { definePluginSlot } from "../slot";

/** A tree entry that stands for the tables of one Conformance Group. A click opens its sample table. */
export type ConformanceTableGroupEntry = {
  groupId: ConformanceGroupId;
  label: string;
  countLabel: string;
  canonicalTableId: TableId;
  canonicalSchemaName: SchemaName;
};

/** A tree entry that stands for a set of schemas that hold the same tables. It expands to those tables. */
export type ConformanceSchemaGroupEntry = {
  label: string;
  countLabel: string;
  tableGroups: ConformanceTableGroupEntry[];
};

export type DatabaseConformanceGroupEntries = {
  schemaGroups: ConformanceSchemaGroupEntry[];
  tableGroupsBySchema: ReadonlyMap<SchemaName, ConformanceTableGroupEntry[]>;
};

export type ConformanceGroupEntriesByDatabase = ReadonlyMap<
  DatabaseId,
  DatabaseConformanceGroupEntries
>;

/** A database of a Data Model table tree; `loaded` is true once its schemas have loaded. */
export type ConformanceTreeDatabase = {
  value: { databaseId: DatabaseId };
  loaded?: boolean;
};

export type ConformanceGroupSettingsProps = {
  groupId: ConformanceGroupId;
  /** "card": a card of the Data Studio table Details tab. "section": a titled section of the admin Table Metadata page. */
  variant: "card" | "section";
};

/** The checkbox selection of the Data Studio table tree. */
export type ConformanceGroupSelectionActionProps = {
  tableIds: TableId[];
  /** `${databaseId}:${schemaName}` */
  schemaIds: SchemaId[];
  databaseIds: DatabaseId[];
  /** Called after the selection was grouped, to clear the selection. */
  onGrouped: () => void;
};

export type ConformanceClosedTableIconProps = {
  table: Pick<Table, "closed_at">;
};

export type ConformanceTableNoteProps = {
  table: Table;
  /** The page that shows the note; the link in it stays on that page. */
  page: "data-studio" | "admin";
};

export type ConformanceFieldNoteProps = {
  field: Field;
  table: Table;
};

export type SharedFieldSettingProps = {
  field: Field;
  tenantGroup: TableConformanceGroupSummary | null | undefined;
  disabled?: boolean;
};

type ConformanceSyncPlugin = {
  isEnabled: boolean;
  /** The group entries of each loaded database in `databases` whose groups have loaded. */
  useGroupEntries: (
    databases: readonly ConformanceTreeDatabase[],
  ) => ConformanceGroupEntriesByDatabase;
  /** What the sample table of a group stands for, which of its tables stay open, and how it was grouped. */
  GroupSettings: ComponentType<ConformanceGroupSettingsProps>;
  /** "Group as partitioned table" or "Group as shards" for a selection that can be grouped by hand. */
  GroupSelectionAction: ComponentType<ConformanceGroupSelectionActionProps>;
  /** A lock icon after the name of a closed table in the trees. Renders nothing for an open table. */
  ClosedTableIcon: ComponentType<ConformanceClosedTableIconProps>;
  TableNote: ComponentType<ConformanceTableNoteProps>;
  FieldNote: ComponentType<ConformanceFieldNoteProps>;
  SharedFieldSetting: ComponentType<SharedFieldSettingProps>;
};

/** The row key of a schema group entry in the Data Model table trees. */
export const getSchemaGroupKey = (databaseId: DatabaseId, label: string) =>
  `schema-group:${databaseId}:${label}`;

/** The row key of a table group entry in the Data Model table trees. */
export const getTableGroupKey = (groupId: ConformanceGroupId) =>
  `table-group:${groupId}`;

const NO_GROUP_ENTRIES: ConformanceGroupEntriesByDatabase = new Map();

const getDefaultConformanceSyncPlugin = (): ConformanceSyncPlugin => ({
  isEnabled: false,
  useGroupEntries: () => NO_GROUP_ENTRIES,
  GroupSettings: PluginPlaceholder,
  GroupSelectionAction: PluginPlaceholder,
  ClosedTableIcon: PluginPlaceholder,
  TableNote: PluginPlaceholder,
  FieldNote: PluginPlaceholder,
  SharedFieldSetting: PluginPlaceholder,
});

export const PLUGIN_CONFORMANCE_SYNC = definePluginSlot(
  getDefaultConformanceSyncPlugin,
);
