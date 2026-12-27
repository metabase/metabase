import type {
  TransformTableRemapping,
  TransformTableRemappingCreator,
} from "metabase-types/api";

export const createMockTransformTableRemappingCreator = (
  opts?: Partial<TransformTableRemappingCreator>,
): TransformTableRemappingCreator => ({
  id: 1,
  email: "user@metabase.test",
  first_name: "Testy",
  last_name: "Tableton",
  common_name: "Testy Tableton",
  ...opts,
});

export const createMockTransformTableRemapping = (
  opts?: Partial<TransformTableRemapping>,
): TransformTableRemapping => ({
  id: 1,
  database_id: 1,
  from_schema: "public",
  from_table_name: "orders",
  to_schema: "staging",
  to_table_name: "orders_copy",
  creator_id: 1,
  created_at: "2026-01-01T00:00:00Z",
  updated_at: "2026-01-01T00:00:00Z",
  creator: createMockTransformTableRemappingCreator(),
  ...opts,
});
