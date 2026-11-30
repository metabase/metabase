import type { GroupTableAccessPolicy } from "metabase-types/api";
import { createMockDatabase, createMockTable } from "metabase-types/api/mocks";

import { getGroupAttributes, getUseDescription } from "./group-attributes";

const SALES_GROUP_ID = 4;
const OTHER_GROUP_ID = 5;

const DATABASES = [
  createMockDatabase({
    id: 1,
    name: "Warehouse",
    router_user_attribute: "region",
    tables: [
      createMockTable({ id: 10, display_name: "Orders" }),
      createMockTable({ id: 11, display_name: "People" }),
    ],
  }),
  createMockDatabase({
    id: 2,
    name: "Hidden",
    router_user_attribute: "hidden_route",
  }),
];

function createPolicy(
  groupId: number,
  tableId: number,
  ...attributeNames: string[]
): GroupTableAccessPolicy {
  return {
    id: tableId,
    group_id: groupId,
    table_id: tableId,
    permission_id: null,
    card_id: null,
    attribute_remappings: Object.fromEntries(
      attributeNames.map((name) => [
        name,
        ["dimension", ["template-tag", name]],
      ]),
    ),
  };
}

describe("getGroupAttributes", () => {
  it("lists each attribute the group's rules read once, naming every rule, and leaves out other groups' rules, databases the group can't view and Metabase's own attributes", () => {
    const attributes = getGroupAttributes({
      groupIds: new Set([SALES_GROUP_ID]),
      policies: [
        createPolicy(SALES_GROUP_ID, 10, "region", "@tenant.slug"),
        createPolicy(SALES_GROUP_ID, 11, "region"),
        createPolicy(OTHER_GROUP_ID, 10, "other_group_filter"),
      ],
      impersonations: [
        { group_id: SALES_GROUP_ID, db_id: 1, attribute: "db_role" },
        { group_id: OTHER_GROUP_ID, db_id: 1, attribute: "other_role" },
      ],
      databases: DATABASES,
      viewableDatabaseIds: new Set([1]),
    });

    expect(
      attributes.map(({ name, uses }) => [name, uses.map(getUseDescription)]),
    ).toEqual([
      [
        "region",
        [
          "Used by row and column security on Orders and People",
          "Used by database routing on Warehouse",
        ],
      ],
      ["db_role", ["Used by connection impersonation on Warehouse"]],
    ]);
  });
});
