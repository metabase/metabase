import type { GroupTableAccessPolicy } from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import {
  createImpersonation,
  createRoute,
  createSandbox,
  createTable,
} from "../components/ExplainAccess/fixtures";

import {
  getGroupAttributes,
  getReadAttributeNames,
  getUseDescription,
} from "./group-attributes";

const SALES_GROUP_ID = 4;
const OTHER_GROUP_ID = 5;

const DATABASES = [
  createMockDatabase({ id: 1, router_user_attribute: "region" }),
  createMockDatabase({ id: 2, router_user_attribute: "hidden_route" }),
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
  it("lists each attribute the group's rules read once, naming each kind of rule once, and leaves out other groups' rules, databases the group can't view and Metabase's own attributes", () => {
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
        ["Used by row and column security", "Used by database routing"],
      ],
      ["db_role", ["Used by connection impersonation"]],
    ]);
  });
});

describe("getReadAttributeNames", () => {
  it("names the attributes of the enforced security rules, impersonations and routes, and not a lifted rule's", () => {
    const names = getReadAttributeNames({
      tables: [
        createTable({
          sandboxes: [
            createSandbox(),
            createSandbox({
              "enforced?": false,
              filters: [
                {
                  attribute: "lifted_filter",
                  value: null,
                  column: "Orders.State",
                  "missing?": true,
                },
              ],
            }),
          ],
        }),
      ],
      impersonations: [
        createImpersonation(),
        createImpersonation({ attribute: "lifted_role", "enforced?": false }),
      ],
      routes: [createRoute()],
    });

    expect([...names]).toEqual(["category", "db_role", "region"]);
  });
});
