import type { DatabaseId } from "./database";
import type {
  SchemaName,
  Table,
  TableConformanceGroupSummary,
  TableId,
} from "./table";

export type ConformanceGroupId = TableConformanceGroupSummary["id"];

/** The one ordered parameter of a Name Template, by which sync can tell the newest tables. */
export type ConformanceOrderedParameter = "DATE" | "YYYY_MM" | "NUM";

/**
 * Which tables of a group stay open. LAST_N: the `value` newest tables. LOOKBACK: the tables of the last `value` days
 * (DATE) or months (YYYY_MM).
 */
export type ConformanceCloseRuleMode = "LAST_N" | "LOOKBACK";

export type ConformanceCloseRule = {
  mode: ConformanceCloseRuleMode;
  value: number;
};

/** A Conformance Group as `GET /api/ee/conformance-sync/database/:id/groups` returns it. */
export type ConformanceGroup = TableConformanceGroupSummary & {
  /** The table name with the repeated part replaced, e.g. `events_{date}`. */
  name_template: string;
  /** The schema of the sample table. */
  canonical_schema: SchemaName | null;
  /** The schema of an INTRA_SCHEMA group, null for a CROSS_SCHEMA group. */
  schema: SchemaName | null;
  /** Null when the Name Template has no ordered parameter, or more than one parameter. */
  ordered_parameter: ConformanceOrderedParameter | null;
  close_rule: ConformanceCloseRule | null;
  open_count: number;
  /** The declaration that sync made the group from, null for a group that sync made on its own. */
  declaration_id: ConformanceDeclarationId | null;
};

/** A set of schemas that hold the same SHARD groups. */
export type ConformanceSchemaSet = {
  label: string;
  schemas: SchemaName[];
  group_ids: ConformanceGroupId[];
  /** The declaration that sync made the groups from, null for groups that sync made on its own. */
  declaration_id: ConformanceDeclarationId | null;
};

export type ListDatabaseConformanceGroupsResponse = {
  groups: ConformanceGroup[];
  schema_sets: ConformanceSchemaSet[];
};

export type ConformanceGroupTable = Pick<
  Table,
  "id" | "schema" | "name" | "display_name"
> & {
  closed_at: string | null;
};

/** A Conformance Group with its member tables, as `GET /api/ee/conformance-sync/group/:id` returns it. */
export type ConformanceGroupDetails = ConformanceGroup & {
  tables: ConformanceGroupTable[];
};

/** The body of `PUT /api/ee/conformance-sync/group/:id/close-rule`. `{ mode: null }` removes the rule. */
export type UpdateConformanceCloseRuleRequest = {
  groupId: ConformanceGroupId;
} & (ConformanceCloseRule | { mode: null });

export type ConformanceDeclarationId = number;

/** PARTITION: tables of one schema that make one partitioned table. SHARD: schemas that hold the same tables. */
export type ConformanceDeclarationKind = "PARTITION" | "SHARD";

/** The kind of the placeholder of a name pattern: `{DATE}`, `{YYYY_MM}`, `{NUM}` or `{KEY}`. */
export type ConformancePatternKeyKind = "DATE" | "YYYY_MM" | "NUM" | "KEY";

/** A grouping that an admin made by hand, as `GET /api/ee/conformance-sync/declaration/:id` returns it. */
export type ConformanceDeclaration = {
  id: ConformanceDeclarationId;
  db_id: DatabaseId;
  kind: ConformanceDeclarationKind;
  name: string;
  /** The schema of the tables of a PARTITION declaration, null for a SHARD declaration. */
  schema: SchemaName | null;
  pattern: string | null;
  /** Whether tables or schemas that match the pattern join at the next sync. */
  auto_add: boolean;
  /** The tables of a PARTITION declaration, empty for a SHARD declaration. */
  table_ids: TableId[];
  /** The schemas of a SHARD declaration, empty for a PARTITION declaration. */
  schemas: SchemaName[];
  sample_table_id: TableId | null;
  sample_schema: SchemaName | null;
  /** The groups that sync made from the declaration. */
  group_ids: ConformanceGroupId[];
};

/** A table of a PARTITION preview. */
export type ConformancePartitionPreviewMember = {
  table_id: TableId;
  schema: SchemaName;
  name: string;
  display_name: string;
  /** False for a table that joins only because its name matches the pattern. */
  selected: boolean;
  /** False for a table whose columns differ from the sample: it stays out of the group. */
  same_columns: boolean;
  differences: string[];
};

/** A schema of a SHARD preview. */
export type ConformanceShardPreviewMember = {
  schema: SchemaName;
  /** False for a schema that joins only because its name matches the pattern. */
  selected: boolean;
  /** False for a schema whose tables differ from the sample shard. */
  same_columns: boolean;
  differences: string[];
};

export type ConformanceDeclarationPreviewMember =
  | ConformancePartitionPreviewMember
  | ConformanceShardPreviewMember;

/** A table name of a SHARD preview, and in how many of the schemas it has the same columns. */
export type ConformanceShardPreviewTable = {
  name: string;
  shard_count: number;
  same_columns: boolean;
};

/** The body of `POST /api/ee/conformance-sync/declaration/preview`. */
export type PreviewConformanceDeclarationRequest = {
  db_id: DatabaseId;
  kind: ConformanceDeclarationKind;
  table_ids?: TableId[];
  schemas?: SchemaName[];
  pattern?: string;
  declaration_id?: ConformanceDeclarationId;
};

/** What the grouping form shows. The preview writes nothing. */
export type ConformanceDeclarationPreview = {
  /** The suggested name. */
  name: string;
  schema: SchemaName | null;
  /** Suggested when the request has no pattern, else the pattern of the request. */
  pattern: string | null;
  key_kind: ConformancePatternKeyKind | null;
  members: ConformanceDeclarationPreviewMember[];
  sample_table_id: TableId | null;
  sample_schema: SchemaName | null;
  /** SHARD only. */
  tables?: ConformanceShardPreviewTable[];
  /** Empty when the declaration can be saved. */
  errors: string[];
};

/** The body of `POST /api/ee/conformance-sync/declaration`. */
export type CreateConformanceDeclarationRequest = {
  db_id: DatabaseId;
  kind: ConformanceDeclarationKind;
  name: string;
  pattern: string | null;
  auto_add: boolean;
  table_ids?: TableId[];
  schemas?: SchemaName[];
  sample_table_id?: TableId | null;
  sample_schema?: SchemaName | null;
};

/** The body of `PUT /api/ee/conformance-sync/declaration/:id`. */
export type UpdateConformanceDeclarationRequest = {
  id: ConformanceDeclarationId;
} & Omit<CreateConformanceDeclarationRequest, "db_id" | "kind">;
