import type {
  PermissionDebugAnswer,
  PermissionDebugCollection,
  PermissionDebugGroupValue,
  PermissionDebugImpersonation,
  PermissionDebugRoute,
  PermissionDebugSandbox,
  PermissionDebugTable,
} from "metabase-types/api";
import { createMockGroup, createMockUser } from "metabase-types/api/mocks";

import type { PreviewTarget } from "../types";

const GROUP_IDS: Record<string, number> = {
  "All Users": 1,
  Sales: 9,
  Support: 10,
};

export const USER_TARGET: PreviewTarget = {
  kind: "user",
  user: createMockUser({ id: 2, common_name: "Sandy Sales" }),
};

export const GROUP_TARGET: PreviewTarget = {
  kind: "group",
  group: createMockGroup({ id: 9, name: "Sales", magic_group_type: null }),
};

export function createGroupValue(
  groupName: string,
  value: string,
  applies = false,
): PermissionDebugGroupValue {
  return {
    "group-id": GROUP_IDS[groupName],
    "group-name": groupName,
    value,
    "applies?": applies,
  };
}

export function createSandbox(
  opts: Partial<PermissionDebugSandbox> = {},
): PermissionDebugSandbox {
  return {
    "sandbox-id": 1,
    "table-id": 1,
    "group-id": 9,
    "group-name": "Sales",
    "enforced?": true,
    "columns-limited?": false,
    filters: [
      {
        attribute: "category",
        value: "Gizmo",
        column: "Products.Category",
        "missing?": false,
      },
    ],
    ...opts,
  };
}

export function createTable(
  opts: Partial<PermissionDebugTable> = {},
): PermissionDebugTable {
  return {
    "table-id": 1,
    "db-id": 1,
    "db-name": "Sample Database",
    schema: "PUBLIC",
    name: "Orders",
    "view-data": {
      value: "unrestricted",
      groups: [
        createGroupValue("Sales", "unrestricted", true),
        createGroupValue("All Users", "blocked"),
      ],
    },
    "create-queries": {
      value: "query-builder",
      groups: [createGroupValue("Sales", "query-builder", true)],
    },
    "download-results": {
      value: "one-million-rows",
      groups: [createGroupValue("Sales", "one-million-rows", true)],
    },
    sandboxes: [],
    "sql-only?": false,
    ...opts,
  };
}

export function createImpersonation(
  opts: Partial<PermissionDebugImpersonation> = {},
): PermissionDebugImpersonation {
  return {
    "db-id": 1,
    "db-name": "Sample Database",
    "group-id": 9,
    "group-name": "Sales",
    attribute: "db_role",
    value: "sales_reader",
    "missing?": false,
    "enforced?": true,
    ...opts,
  };
}

export function createRoute(
  opts: Partial<PermissionDebugRoute> = {},
): PermissionDebugRoute {
  return {
    "db-id": 1,
    "db-name": "Sample Database",
    attribute: "region",
    value: "east",
    status: "routed",
    "destination-id": 7,
    "destination-name": "East warehouse",
    ...opts,
  };
}

export function createCollection(
  opts: Partial<PermissionDebugCollection> = {},
): PermissionDebugCollection {
  return {
    "collection-id": 5,
    name: "Sales reports",
    "personal?": false,
    value: "curate",
    "by-rule": false,
    groups: [
      createGroupValue("Sales", "curate", true),
      createGroupValue("All Users", "none"),
    ],
    ...opts,
  };
}

export function createAnswer(
  opts: Partial<PermissionDebugAnswer> = {},
): PermissionDebugAnswer {
  return {
    decision: "allow",
    segment: [],
    reasons: {},
    ...opts,
  };
}
