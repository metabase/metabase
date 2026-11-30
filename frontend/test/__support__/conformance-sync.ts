import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { screen, within } from "__support__/ui";
import {
  createMockConformanceGroup,
  createMockConformanceGroupDetails,
  createMockConformanceGroupTable,
  createMockConformanceSchemaSet,
  createMockDatabase,
  createMockField,
  createMockListDatabaseConformanceGroupsResponse,
  createMockTable,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

// A database with a partitioned table in "analytics" and a table in the shards "tenant_acme" and "tenant_beta", for
// the specs of the Data Model table trees.
export const DB_ID = 10;
export const EVENT_ID_FIELD = createMockField({
  id: 3011,
  table_id: 301,
  name: "event_id",
  display_name: "Event ID",
});
export const EVENTS_1 = createMockTable({
  id: 301,
  db_id: DB_ID,
  schema: "analytics",
  name: "events_2026_11_01",
  display_name: "Events 2026 11 01",
  fields: [EVENT_ID_FIELD],
});
export const EVENTS_2 = createMockTable({
  id: 302,
  db_id: DB_ID,
  schema: "analytics",
  name: "events_2026_11_02",
  display_name: "Events 2026 11 02",
  closed_at: "2026-11-20T00:00:00Z",
});
const ACME_CUSTOMERS = createMockTable({
  id: 311,
  db_id: DB_ID,
  schema: "tenant_acme",
  name: "customers",
  display_name: "Customers",
});
const BETA_CUSTOMERS = createMockTable({
  id: 312,
  db_id: DB_ID,
  schema: "tenant_beta",
  name: "customers",
  display_name: "Customers",
});
export const DATABASE = createMockDatabase({
  id: DB_ID,
  name: "Conformance demo",
  tables: [EVENTS_1, EVENTS_2, ACME_CUSTOMERS, BETA_CUSTOMERS],
});

export const EVENTS_GROUP = createMockConformanceGroup({
  id: 1,
  axis: "PARTITION",
  schema_scope: "INTRA_SCHEMA",
  name_template: "events_{date}",
  member_count: 2,
  canonical_table_id: EVENTS_1.id,
  canonical_schema: "analytics",
  schema: "analytics",
  ordered_parameter: "DATE",
  close_rule: { mode: "LAST_N", value: 1 },
  open_count: 1,
});
export const CUSTOMERS_GROUP = createMockConformanceGroup({
  id: 2,
  axis: "SHARD",
  schema_scope: "CROSS_SCHEMA",
  name_template: "customers",
  member_count: 2,
  canonical_table_id: ACME_CUSTOMERS.id,
  canonical_schema: "tenant_acme",
  schema: null,
});
export const GROUPS = createMockListDatabaseConformanceGroupsResponse({
  groups: [EVENTS_GROUP, CUSTOMERS_GROUP],
  schema_sets: [
    createMockConformanceSchemaSet({
      label: "tenant_*",
      schemas: ["tenant_acme", "tenant_beta"],
      group_ids: [CUSTOMERS_GROUP.id],
    }),
  ],
});
export const EVENTS_GROUP_DETAILS = createMockConformanceGroupDetails({
  ...EVENTS_GROUP,
  tables: [EVENTS_1, EVENTS_2].map((table) =>
    createMockConformanceGroupTable({
      id: table.id,
      schema: table.schema,
      name: table.name,
      display_name: table.display_name,
      closed_at: table.closed_at ?? null,
    }),
  ),
});

/** Turns on the conformance_sync plugin, and returns the store state of an admin with the feature. */
export function setupConformanceSyncPlugin() {
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({ conformance_sync: true }),
    }),
  });
  setupEnterpriseOnlyPlugin("conformance_sync");
  return state;
}

export function getTreeRows() {
  return screen.getAllByTestId("tree-item");
}

export async function findRowByText(text: string) {
  await screen.findByText(text);
  const row = getTreeRows().find(
    (row) => within(row).queryByText(text) != null,
  );
  if (row == null) {
    throw new Error(`No tree row for ${text}`);
  }
  return row;
}

/** The JSON bodies of the calls of the fetch-mock route `name`, oldest first. */
export function getRequestBodies(name: string): unknown[] {
  return fetchMock.callHistory.calls(name).map((call) => {
    const body: unknown = JSON.parse(String(call.options.body));
    return body;
  });
}
