import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupListDatabaseConformanceGroupsEndpoint,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { Table } from "metabase-types/api";
import {
  createMockConformanceGroup,
  createMockConformanceSchemaSet,
  createMockListDatabaseConformanceGroupsResponse,
  createMockTable,
  createMockTableConformanceGroupSummary,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { TableSection } from "./TableSection";

type SetupOpts = {
  table: Table;
};

function setup({ table }: SetupOpts) {
  setupTableEndpoints(table);
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ conformance_sync: true }),
  });
  setupEnterpriseOnlyPlugin("conformance_sync");

  renderWithProviders(
    <Route
      path="/"
      element={
        <TableSection
          table={table}
          fieldId={undefined}
          withName
          getFieldHref={(fieldId) => `/field/${fieldId}`}
          onSyncOptionsClick={jest.fn<void, []>()}
        />
      }
    />,
    { withRouter: true, storeInitialState: createMockState({ settings }) },
  );
}

describe("TableSection (conformance sync)", () => {
  it("says which shards the table is a part of, with a link to them", async () => {
    const shardGroup = createMockTableConformanceGroupSummary({
      id: 7,
      axis: "SHARD",
      member_count: 8,
    });
    const table = createMockTable({
      id: 12,
      db_id: 3,
      schema: "tenant_globex",
      conformance_group: { ...shardGroup, tenant_group: shardGroup },
    });
    setupListDatabaseConformanceGroupsEndpoint(
      3,
      createMockListDatabaseConformanceGroupsResponse({
        groups: [
          createMockConformanceGroup({
            id: 7,
            axis: "SHARD",
            name_template: "customers",
            canonical_table_id: 11,
            canonical_schema: "tenant_acme",
          }),
        ],
        schema_sets: [
          createMockConformanceSchemaSet({ label: "tenant_*", group_ids: [7] }),
        ],
      }),
    );
    setup({ table });

    const note = await screen.findByTestId("tenant-group-note");
    expect(note).toHaveTextContent("This table is a shard segment of tenant_*");
    expect(screen.getByRole("link", { name: "tenant_*" })).toHaveAttribute(
      "href",
      "/admin/datamodel/database/3/schema/3:tenant_acme/table/11?group=7",
    );
  });

  it("says nothing for a table that does not repeat in each schema", () => {
    setup({ table: createMockTable() });

    expect(screen.queryByTestId("tenant-group-note")).not.toBeInTheDocument();
  });
});
