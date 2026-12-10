import type { GroupTableAccessPolicy } from "metabase-types/api";
import {
  createMockDatabase,
  createMockGroupTableAccessPolicy,
  createMockSandboxQuestion,
} from "metabase-types/api/mocks";

import { getGroupAttributes, getUseDescription } from "./group-attributes";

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
  return createMockGroupTableAccessPolicy({
    id: tableId,
    group_id: groupId,
    table_id: tableId,
    attribute_remappings: Object.fromEntries(
      attributeNames.map((name) => [
        name,
        ["dimension", ["template-tag", name]],
      ]),
    ),
  });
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

  it("skips a policy that filters by a query with no attribute remappings", () => {
    // the API sends null here, which GroupTableAccessPolicy's type doesn't allow
    const savedQuestionPolicy = {
      ...createPolicy(SALES_GROUP_ID, 12),
      questions: [createMockSandboxQuestion({ id: 139 })],
      attribute_remappings: null,
    } as unknown as GroupTableAccessPolicy;

    const attributes = getGroupAttributes({
      groupIds: new Set([SALES_GROUP_ID]),
      policies: [
        savedQuestionPolicy,
        createPolicy(SALES_GROUP_ID, 10, "region"),
      ],
      impersonations: [],
      databases: [],
      viewableDatabaseIds: new Set(),
    });

    expect(attributes.map(({ name }) => name)).toEqual(["region"]);
  });
});
