import type {
  ConformanceDeclaration,
  ConformanceDeclarationPreview,
  ConformanceGroup,
  ConformanceGroupDetails,
  ConformanceGroupTable,
  ConformancePartitionPreviewMember,
  ConformanceSchemaSet,
  ConformanceShardPreviewMember,
  ListDatabaseConformanceGroupsResponse,
  TableConformanceGroupSummary,
} from "metabase-types/api";

export const createMockTableConformanceGroupSummary = (
  opts?: Partial<TableConformanceGroupSummary>,
): TableConformanceGroupSummary => ({
  id: 1,
  schema_scope: "CROSS_SCHEMA",
  axis: "SHARD",
  member_count: 2,
  canonical_table_id: 1,
  ...opts,
});

export const createMockConformanceGroup = (
  opts?: Partial<ConformanceGroup>,
): ConformanceGroup => ({
  id: 1,
  axis: "PARTITION",
  schema_scope: "INTRA_SCHEMA",
  name_template: "events_{date}",
  member_count: 2,
  canonical_table_id: 1,
  canonical_schema: "public",
  schema: "public",
  ordered_parameter: null,
  close_rule: null,
  open_count: 2,
  declaration_id: null,
  ...opts,
});

export const createMockConformanceSchemaSet = (
  opts?: Partial<ConformanceSchemaSet>,
): ConformanceSchemaSet => ({
  label: "tenant_*",
  schemas: ["tenant_a", "tenant_b"],
  group_ids: [],
  declaration_id: null,
  ...opts,
});

export const createMockListDatabaseConformanceGroupsResponse = (
  opts?: Partial<ListDatabaseConformanceGroupsResponse>,
): ListDatabaseConformanceGroupsResponse => ({
  groups: [],
  schema_sets: [],
  ...opts,
});

export const createMockConformanceGroupTable = (
  opts?: Partial<ConformanceGroupTable>,
): ConformanceGroupTable => ({
  id: 1,
  schema: "public",
  name: "events_2026_11_01",
  display_name: "Events 2026 11 01",
  closed_at: null,
  ...opts,
});

export const createMockConformanceGroupDetails = (
  opts?: Partial<ConformanceGroupDetails>,
): ConformanceGroupDetails => ({
  ...createMockConformanceGroup(),
  tables: [],
  ...opts,
});

export const createMockConformanceDeclaration = (
  opts?: Partial<ConformanceDeclaration>,
): ConformanceDeclaration => ({
  id: 1,
  db_id: 1,
  kind: "PARTITION",
  name: "orders",
  schema: "public",
  pattern: "orders_{KEY}",
  auto_add: true,
  table_ids: [1, 2],
  schemas: [],
  sample_table_id: 1,
  sample_schema: null,
  group_ids: [],
  ...opts,
});

export const createMockConformancePartitionPreviewMember = (
  opts?: Partial<ConformancePartitionPreviewMember>,
): ConformancePartitionPreviewMember => ({
  table_id: 1,
  schema: "public",
  name: "orders_acme",
  display_name: "Orders Acme",
  selected: true,
  same_columns: true,
  differences: [],
  ...opts,
});

export const createMockConformanceShardPreviewMember = (
  opts?: Partial<ConformanceShardPreviewMember>,
): ConformanceShardPreviewMember => ({
  schema: "tenant_acme",
  selected: true,
  same_columns: true,
  differences: [],
  ...opts,
});

export const createMockConformanceDeclarationPreview = (
  opts?: Partial<ConformanceDeclarationPreview>,
): ConformanceDeclarationPreview => ({
  name: "orders",
  schema: "public",
  pattern: "orders_{KEY}",
  key_kind: "KEY",
  members: [],
  sample_table_id: null,
  sample_schema: null,
  errors: [],
  ...opts,
});
