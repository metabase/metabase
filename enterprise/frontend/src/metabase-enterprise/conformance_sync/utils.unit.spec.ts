import {
  createMockConformanceGroup,
  createMockConformanceSchemaSet,
  createMockListDatabaseConformanceGroupsResponse,
} from "metabase-types/api/mocks";

import { getGroupEntries } from "./utils";

describe("getGroupEntries", () => {
  it("puts each PARTITION group in its schema, sorted by Name Template", () => {
    const entries = getGroupEntries(
      createMockListDatabaseConformanceGroupsResponse({
        groups: [
          createMockConformanceGroup({
            id: 1,
            name_template: "events_{date}",
            member_count: 30,
            canonical_table_id: 11,
            canonical_schema: "analytics",
            schema: "analytics",
          }),
          createMockConformanceGroup({
            id: 2,
            name_template: "clicks_{date}",
            member_count: 1,
            canonical_table_id: 12,
            canonical_schema: "analytics",
            schema: "analytics",
          }),
        ],
      }),
    );

    expect(entries.schemaGroups).toEqual([]);
    expect(entries.tableGroupsBySchema.get("analytics")).toEqual([
      {
        groupId: 2,
        label: "clicks_{date}",
        countLabel: "1 partition",
        canonicalTableId: 12,
        canonicalSchemaName: "analytics",
      },
      {
        groupId: 1,
        label: "events_{date}",
        countLabel: "30 partitions",
        canonicalTableId: 11,
        canonicalSchemaName: "analytics",
      },
    ]);
  });

  it("adds the open table count to a group with a close rule", () => {
    const entries = getGroupEntries(
      createMockListDatabaseConformanceGroupsResponse({
        groups: [
          createMockConformanceGroup({
            id: 1,
            name_template: "events_{DATE}",
            member_count: 30,
            canonical_table_id: 11,
            canonical_schema: "analytics",
            schema: "analytics",
            ordered_parameter: "DATE",
            close_rule: { mode: "LOOKBACK", value: 7 },
            open_count: 9,
          }),
          createMockConformanceGroup({
            id: 2,
            name_template: "clicks_{DATE}",
            member_count: 30,
            canonical_table_id: 12,
            canonical_schema: "analytics",
            schema: "analytics",
            ordered_parameter: "DATE",
            close_rule: null,
            open_count: 30,
          }),
        ],
      }),
    );

    expect(
      entries.tableGroupsBySchema
        .get("analytics")
        ?.map(({ label, countLabel }) => ({ label, countLabel })),
    ).toEqual([
      { label: "clicks_{DATE}", countLabel: "30 partitions" },
      { label: "events_{DATE}", countLabel: "30 partitions · 9 open" },
    ]);
  });

  it("makes a schema entry for each schema set with its SHARD groups", () => {
    const entries = getGroupEntries(
      createMockListDatabaseConformanceGroupsResponse({
        groups: [
          createMockConformanceGroup({
            id: 3,
            axis: "SHARD",
            schema_scope: "CROSS_SCHEMA",
            name_template: "orders",
            member_count: 8,
            canonical_table_id: 21,
            canonical_schema: "tenant_acme",
            schema: null,
          }),
          createMockConformanceGroup({
            id: 4,
            axis: "SHARD",
            schema_scope: "CROSS_SCHEMA",
            name_template: "customers",
            member_count: 8,
            canonical_table_id: 22,
            canonical_schema: "tenant_acme",
            schema: null,
          }),
        ],
        schema_sets: [
          createMockConformanceSchemaSet({
            label: "tenant_*",
            schemas: ["tenant_acme", "tenant_beta"],
            group_ids: [3, 4],
          }),
        ],
      }),
    );

    expect(entries.tableGroupsBySchema.size).toBe(0);
    expect(entries.schemaGroups).toEqual([
      {
        label: "tenant_*",
        countLabel: "2 shards",
        tableGroups: [
          expect.objectContaining({ groupId: 4, label: "customers" }),
          expect.objectContaining({ groupId: 3, label: "orders" }),
        ],
      },
    ]);
  });

  it("skips groups without a sample table, and schema sets left with no group", () => {
    const entries = getGroupEntries(
      createMockListDatabaseConformanceGroupsResponse({
        groups: [
          createMockConformanceGroup({ id: 5, canonical_table_id: null }),
          createMockConformanceGroup({
            id: 6,
            axis: "SHARD",
            canonical_table_id: null,
          }),
        ],
        schema_sets: [createMockConformanceSchemaSet({ group_ids: [6, 99] })],
      }),
    );

    expect(entries.schemaGroups).toEqual([]);
    expect(entries.tableGroupsBySchema.size).toBe(0);
  });
});
