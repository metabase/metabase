import type { Card, CardType } from "./card";
import type { Collection, CollectionId } from "./collection";
import type { Database, DatabaseId, InitialSyncStatus } from "./database";
import type { DatasetData } from "./dataset";
import type { Field, FieldId } from "./field";
import type { Measure } from "./measure";
import { dateTimeAbsoluteUnits } from "./query";
import type { Segment, SegmentId } from "./segment";
import type { Transform } from "./transform";
import type { UserId, UserInfo } from "./user";

export type TableEntityType = string;

export type TableId = number;
export type SchemaId = string; // ideally this should be typed as `${DatabaseId}:${SchemaName}`

export type TableDataLayer = "hidden" | "internal" | "final";

export type TableDataSource =
  | "ingested"
  | "transform"
  | "metabase-transform"
  | "source-data"
  | "upload";

export type TableFieldOrder = "database" | "alphabetical" | "custom" | "smart";

export type Table = {
  id: TableId;
  type?: CardType;
  name: string;
  display_name: string;
  description: string | null;
  entity_type?: TableEntityType | null;

  db_id: DatabaseId;
  db?: Database;

  schema: SchemaName;

  fks?: ForeignKey[];
  fields?: Field[];
  segments?: Segment[];
  measures?: Measure[];
  metrics?: Card[];
  field_order: TableFieldOrder;

  active: boolean;
  initial_sync_status: InitialSyncStatus;
  is_upload: boolean;
  is_writable?: boolean;
  caveats?: string;
  points_of_interest?: string;
  created_at: string;
  updated_at: string;

  data_source: TableDataSource | null;
  data_layer: TableDataLayer;
  owner_email: string | null;
  owner_user_id: UserId | null;
  owner?: TableOwner | { email: string } | null;
  estimated_row_count?: number | null;
  view_count: number;
  transform?: Transform | null;

  collection?: Collection | null;
  can_write?: boolean;

  required_filter_field_id?: FieldId | null;
  required_filter_default?: TableRequiredFilterDefault | null;
  required_filter_set_at?: string | null;
  default_segment_id?: SegmentId | null;
};

export const TABLE_REQUIRED_FILTER_DEFAULT_UNITS = [
  "millisecond",
  "second",
  ...dateTimeAbsoluteUnits,
] as const;

export type TableRequiredFilterDefaultUnit =
  (typeof TABLE_REQUIRED_FILTER_DEFAULT_UNITS)[number];

export const TABLE_REQUIRED_FILTER_DEFAULT_OPERATORS = [
  "=",
  "!=",
  "in",
  "not-in",
  ">",
  ">=",
  "<",
  "<=",
  "between",
  "contains",
  "does-not-contain",
  "starts-with",
  "ends-with",
  "is-empty",
  "not-empty",
  "is-null",
  "not-null",
  "time-interval",
  "relative-time-interval",
] as const;

export type TableRequiredFilterDefaultOperator =
  (typeof TABLE_REQUIRED_FILTER_DEFAULT_OPERATORS)[number];

export type TableRequiredFilterDefaultArg = string | number | boolean;

export type TableRequiredFilterDefaultOptions = {
  "include-current"?: boolean;
  "case-sensitive"?: boolean;
};

export type TableRequiredFilterDefault = {
  type: "filter";
  operator: TableRequiredFilterDefaultOperator;
  args: TableRequiredFilterDefaultArg[];
  options?: TableRequiredFilterDefaultOptions;
};

export type TableOwner = Pick<
  UserInfo,
  "id" | "email" | "first_name" | "last_name"
>;

export type TablePublishingInfo = {
  published_at: string;
  published_by: Pick<UserInfo, "id" | "common_name"> | null;
};

export type SchemaName = string;

export interface Schema {
  id: SchemaId;
  name: SchemaName;
}

export interface SchemaListQuery {
  dbId: DatabaseId;
  include_hidden?: boolean;
  include_editable_data_model?: boolean;
}

export interface TableMetadataQuery {
  include_sensitive_fields?: boolean;
  include_hidden_fields?: boolean;
  include_editable_data_model?: boolean;
}

export type TableListQuery = {
  dbId?: DatabaseId;
  schemaName?: string;
  include_hidden?: boolean;
  include_editable_data_model?: boolean;
  /** `GET /api/table` spells this filter with hyphens and ignores `include_editable_data_model` */
  "include-editable-data-model"?: boolean;
  remove_inactive?: boolean;
  skip_fields?: boolean;
  "can-query"?: boolean;

  term?: string;
  "data-layer"?: TableDataLayer;
  "data-source"?: string | null;
  "owner-user-id"?: UserId | null;
  "owner-email"?: string | null;
  "unused-only"?: boolean | null;
  "orphan-only"?: boolean;
  "published-only"?: boolean | null;
};

/** The query params of `GET /api/table` that a request for table summaries sends. */
export type ListTableSummariesRequest = {
  "include-editable-data-model"?: boolean;
};

/** What `GET /api/table` returns, before its rows are cut down to `TableSummary`. */
export type ListTableSummariesResponse = Table[];

/** The fields of a `GET /api/table` row that summaries of many tables read. */
export type TableSummary = Pick<
  Table,
  | "id"
  | "db_id"
  | "schema"
  | "owner_user_id"
  | "owner_email"
  | "data_layer"
  | "estimated_row_count"
  | "collection"
>;

export interface ForeignKey {
  origin?: Field;
  origin_id: FieldId;
  destination?: Field;
  destination_id: FieldId;
  relationship: "Mt1";
}

export interface GetTableRequest {
  id: TableId;
  include_editable_data_model?: boolean;
}

export interface GetTableQueryMetadataRequest {
  id: TableId;
  include_sensitive_fields?: boolean;
  include_hidden_fields?: boolean;
  include_editable_data_model?: boolean;
}

export interface UpdateTableRequest {
  id: TableId;
  display_name?: string;
  description?: string | null;
  caveats?: string;
  points_of_interest?: string;
  show_in_getting_started?: boolean;
  field_order?: TableFieldOrder;

  data_source?: TableDataSource | null;
  data_layer?: TableDataLayer;
  entity_type?: TableEntityType | null;
  owner_email?: string | null;
  owner_user_id?: UserId | null;
  collection_id?: CollectionId | null;
  required_filter_field_id?: FieldId | null;
  required_filter_default?: TableRequiredFilterDefault | null;
  default_segment_id?: SegmentId | null;
}

export interface UpdateTableListRequest {
  ids: TableId[];
  display_name?: string;
  description?: string;
  caveats?: string;
  points_of_interest?: string;
  show_in_getting_started?: boolean;

  data_source?: TableDataSource | null;
  data_layer?: TableDataLayer;
  entity_type?: TableEntityType | null;
  owner_email?: string | null;
  owner_user_id?: UserId | null;
}

export interface UpdateTableFieldsOrderRequest {
  id: TableId;
  field_order: FieldId[];
}

export interface EditTablesRequest {
  database_ids?: DatabaseId[];
  schema_ids?: SchemaId[];
  table_ids?: TableId[];
  data_authority?: string;
  data_source?: TableDataSource | null;
  data_layer?: TableDataLayer;
  owner_email?: string | null;
  owner_user_id?: UserId | null;
  entity_type?: TableEntityType | null;
}

export interface SyncTablesSchemaRequest {
  database_ids?: DatabaseId[];
  schema_ids?: SchemaId[];
  table_ids?: TableId[];
}

export interface RescanTablesValuesRequest {
  database_ids?: DatabaseId[];
  schema_ids?: SchemaId[];
  table_ids?: TableId[];
}

export interface DiscardTablesValuesRequest {
  database_ids?: DatabaseId[];
  schema_ids?: SchemaId[];
  table_ids?: TableId[];
}

export type UploadManagementResponse = Table[];

export interface DeleteUploadTableRequest {
  tableId: TableId;
  "archive-cards"?: boolean;
}

export interface GetTableDataRequest {
  tableId: TableId;
}

export type TableData = {
  data: DatasetData;
  database_id: DatabaseId;
  table_id: TableId;
  row_count: number;
  running_time: number;
  error?:
    | string
    | {
        status: number; // HTTP status code
        data?: string;
      };
  error_type?: string;
  error_is_curated?: boolean;
  status?: string;
  /** In milliseconds */
  average_execution_time?: number;
  /** A date in ISO 8601 format */
  started_at?: string;
};

export interface BulkTableInfo {
  id: TableId;
  db_id: DatabaseId;
  name: string;
  display_name: string;
  schema: string | null;
  is_published: boolean;
}

export interface BulkTableRequest {
  database_ids?: DatabaseId[];
  schema_ids?: SchemaId[];
  table_ids?: TableId[];
  collection_id?: CollectionId;
}

export interface BulkTableSelectionInfo {
  // if only one table was selected, returns this table, otherwise null
  selected_table: BulkTableInfo | null;
  // tables outside the selection that use selected tables for remapping
  published_downstream_tables: BulkTableInfo[];
  // tables outside the selection that are used for remapping by selected tables
  unpublished_upstream_tables: BulkTableInfo[];
}

export interface PublishTablesResponse {
  target_collection: Collection | null;
}

export type TableUserSettings = {
  id: number;
  table_id: TableId;
  display_name: string | null;
  description: string | null;
  collection_id: CollectionId | null;
  is_published: boolean;
  table?: Table;
  collection?: Collection | null;
};
