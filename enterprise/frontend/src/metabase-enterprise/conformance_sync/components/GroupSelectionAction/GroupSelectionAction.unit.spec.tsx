import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupConformanceGroupEndpoint,
  setupCreateConformanceDeclarationEndpoint,
  setupListConformanceDeclarationsEndpoint,
  setupListDatabaseConformanceGroupsEndpoint,
  setupPreviewConformanceDeclarationEndpoint,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import * as Urls from "metabase/urls";
import type {
  ConformanceDeclaration,
  ConformanceDeclarationPreview,
  DatabaseId,
  ListDatabaseConformanceGroupsResponse,
  PreviewConformanceDeclarationRequest,
  SchemaId,
  TableId,
} from "metabase-types/api";
import {
  createMockConformanceDeclaration,
  createMockConformanceDeclarationPreview,
  createMockConformanceGroup,
  createMockConformanceGroupDetails,
  createMockConformancePartitionPreviewMember,
  createMockConformanceSchemaSet,
  createMockConformanceShardPreviewMember,
  createMockListDatabaseConformanceGroupsResponse,
  createMockTable,
} from "metabase-types/api/mocks";

import { GroupSelectionAction } from "./GroupSelectionAction";

const DB_ID = 3;
const OTHER_DB_ID = 4;

const ORDERS_ACME = createMockTable({
  id: 12,
  db_id: DB_ID,
  schema: "public",
  name: "orders_acme",
});
const ORDERS_BETA = createMockTable({
  id: 13,
  db_id: DB_ID,
  schema: "public",
  name: "orders_beta",
});
const ORDERS_GAMMA = createMockTable({
  id: 14,
  db_id: DB_ID,
  schema: "public",
  name: "orders_gamma",
});
const OTHER_SCHEMA_TABLE = createMockTable({
  id: 21,
  db_id: DB_ID,
  schema: "archive",
  name: "orders_old",
});
const TABLES = [ORDERS_ACME, ORDERS_BETA, ORDERS_GAMMA, OTHER_SCHEMA_TABLE];

const TABLE_NAMES = new Map(TABLES.map((table) => [table.id, table.name]));

/** Answers like the backend: the requested tables, one more that matches the pattern, and an error below 2. */
function getPartitionPreview({
  table_ids = [],
  pattern,
}: PreviewConformanceDeclarationRequest): ConformanceDeclarationPreview {
  return createMockConformanceDeclarationPreview({
    name: "orders",
    schema: "public",
    pattern: pattern ?? "orders_{KEY}",
    key_kind: "KEY",
    members: [
      ...table_ids.map((tableId) =>
        createMockConformancePartitionPreviewMember({
          table_id: tableId,
          schema: "public",
          name: TABLE_NAMES.get(tableId),
          selected: true,
          same_columns: tableId !== ORDERS_GAMMA.id,
          differences:
            tableId === ORDERS_GAMMA.id ? ["+ legal_notes (type/Text)"] : [],
        }),
      ),
      createMockConformancePartitionPreviewMember({
        table_id: 99,
        name: "orders_delta",
        selected: false,
      }),
    ],
    sample_table_id: table_ids[0] ?? null,
    errors: table_ids.length < 2 ? ["Select 2 or more tables"] : [],
  });
}

function getShardPreview({
  schemas = [],
  pattern,
}: PreviewConformanceDeclarationRequest): ConformanceDeclarationPreview {
  return createMockConformanceDeclarationPreview({
    name: "tenant",
    schema: null,
    pattern: pattern ?? "tenant_*",
    key_kind: null,
    members: [
      ...schemas.map((schema) =>
        createMockConformanceShardPreviewMember({ schema, selected: true }),
      ),
      createMockConformanceShardPreviewMember({
        schema: "tenant_delta",
        selected: false,
      }),
      createMockConformanceShardPreviewMember({
        schema: "tenant_omega",
        selected: false,
      }),
    ],
    sample_schema: schemas[1] ?? null,
    tables: [
      { name: "orders", shard_count: 2, same_columns: true },
      { name: "customers", shard_count: 2, same_columns: true },
      { name: "audit_log", shard_count: 1, same_columns: false },
    ],
  });
}

const GROUP = createMockConformanceGroupDetails({
  id: 41,
  canonical_table_id: ORDERS_BETA.id,
  canonical_schema: "public",
});

type SetupOpts = {
  tableIds?: TableId[];
  schemaIds?: SchemaId[];
  databaseIds?: DatabaseId[];
  declarations?: ConformanceDeclaration[];
  groups?: ListDatabaseConformanceGroupsResponse;
  preview?: (
    body: PreviewConformanceDeclarationRequest,
  ) => ConformanceDeclarationPreview;
  createResponse?: ConformanceDeclaration | { status: number; body?: unknown };
};

function setup({
  tableIds = [],
  schemaIds = [],
  databaseIds = [],
  declarations = [],
  groups = createMockListDatabaseConformanceGroupsResponse({
    groups: [],
    schema_sets: [],
  }),
  preview = getPartitionPreview,
  createResponse = createMockConformanceDeclaration({
    db_id: DB_ID,
    group_ids: [GROUP.id],
  }),
}: SetupOpts = {}) {
  TABLES.forEach((table) => setupTableEndpoints(table));
  setupListConformanceDeclarationsEndpoint(DB_ID, declarations);
  setupListConformanceDeclarationsEndpoint(OTHER_DB_ID, []);
  setupListDatabaseConformanceGroupsEndpoint(DB_ID, groups);
  setupListDatabaseConformanceGroupsEndpoint(
    OTHER_DB_ID,
    createMockListDatabaseConformanceGroupsResponse({
      groups: [],
      schema_sets: [],
    }),
  );
  setupPreviewConformanceDeclarationEndpoint(preview);
  setupCreateConformanceDeclarationEndpoint(createResponse);
  setupConformanceGroupEndpoint(GROUP);
  const onGrouped = jest.fn();

  const { router } = renderWithProviders(
    <>
      <GroupSelectionAction
        tableIds={tableIds}
        schemaIds={schemaIds}
        databaseIds={databaseIds}
        onGrouped={onGrouped}
      />
      <UndoListing />
    </>,
    { withRouter: true },
  );

  return { onGrouped, getLocation: () => router?.location };
}

async function findActionButton(name: string) {
  // the name of the button starts with the name of its icon
  const button = await screen.findByRole("button", {
    name: new RegExp(`${name}$`),
  });
  return button;
}

async function waitForTablesToLoad(tableIds: TableId[]) {
  await waitFor(() => {
    tableIds.forEach((tableId) => {
      expect(fetchMock.callHistory.called(`path:/api/table/${tableId}`)).toBe(
        true,
      );
    });
  });
}

function getPreviewBodies(): unknown[] {
  return fetchMock.callHistory
    .calls("conformance-declaration-preview")
    .map((call) => {
      const body: unknown = JSON.parse(String(call.options.body));
      return body;
    });
}

function getCreateBody(): unknown {
  const call = fetchMock.callHistory.lastCall("conformance-declaration-create");
  const body: unknown = JSON.parse(String(call?.options.body));
  return body;
}

async function openForm(buttonName: string) {
  const button = await findActionButton(buttonName);
  await waitFor(() => expect(button).toBeEnabled());
  await userEvent.click(button);
  return screen.findByTestId("grouping-form");
}

async function findMemberNames(form: HTMLElement) {
  await within(form).findAllByTestId("grouping-member");
  return within(form)
    .getAllByTestId("grouping-member")
    .map(
      (member) =>
        within(member).getByTestId("grouping-member-name").textContent,
    );
}

describe("GroupSelectionAction", () => {
  describe("which button the selection gets", () => {
    it("offers to group 2 or more tables of one schema as a partitioned table", async () => {
      setup({ tableIds: [ORDERS_ACME.id, ORDERS_BETA.id] });

      const button = await findActionButton("Group as partitioned table");
      await waitFor(() => expect(button).toBeEnabled());
      expect(
        screen.queryByRole("button", { name: "Group as shards" }),
      ).not.toBeInTheDocument();
    });

    it("offers nothing when every selected schema is already a shard", async () => {
      setup({
        schemaIds: [`${DB_ID}:tenant_acme`, `${DB_ID}:tenant_beta`],
        groups: createMockListDatabaseConformanceGroupsResponse({
          groups: [],
          schema_sets: [
            createMockConformanceSchemaSet({
              label: "tenant_*",
              schemas: ["tenant_acme", "tenant_beta", "tenant_delta"],
            }),
          ],
        }),
      });

      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(`conformance-groups-${DB_ID}`),
        ).toBe(true),
      );
      await waitFor(() =>
        expect(
          screen.queryByTestId("group-selection-action"),
        ).not.toBeInTheDocument(),
      );
    });

    it("offers to group schemas as shards when one of them is not a shard yet", async () => {
      setup({
        schemaIds: [`${DB_ID}:tenant_acme`, `${DB_ID}:tenant_new`],
        preview: getShardPreview,
        groups: createMockListDatabaseConformanceGroupsResponse({
          groups: [],
          schema_sets: [
            createMockConformanceSchemaSet({
              label: "tenant_*",
              schemas: ["tenant_acme", "tenant_beta"],
            }),
          ],
        }),
      });

      const button = await findActionButton("Group as shards");
      await waitFor(() => expect(button).toBeEnabled());
    });

    it("offers nothing when every selected table is already a partition", async () => {
      const group = createMockConformanceGroup({ id: 77, axis: "PARTITION" });
      const partitions = [
        createMockTable({
          id: 901,
          db_id: DB_ID,
          schema: "public",
          conformance_group_id: group.id,
        }),
        createMockTable({
          id: 902,
          db_id: DB_ID,
          schema: "public",
          conformance_group_id: group.id,
        }),
      ];
      partitions.forEach((table) => setupTableEndpoints(table));
      setup({
        tableIds: partitions.map((table) => table.id),
        groups: createMockListDatabaseConformanceGroupsResponse({
          groups: [group],
          schema_sets: [],
        }),
      });

      await waitForTablesToLoad(partitions.map((table) => table.id));
      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(`conformance-groups-${DB_ID}`),
        ).toBe(true),
      );
      await waitFor(() =>
        expect(
          screen.queryByTestId("group-selection-action"),
        ).not.toBeInTheDocument(),
      );
    });

    it("offers to group 2 or more schemas of one database as shards", async () => {
      setup({
        schemaIds: [`${DB_ID}:tenant_acme`, `${DB_ID}:tenant_beta`],
        preview: getShardPreview,
      });

      const button = await findActionButton("Group as shards");
      await waitFor(() => expect(button).toBeEnabled());
    });

    it("offers shards when the selected tables are in the selected schemas", async () => {
      setup({
        tableIds: [OTHER_SCHEMA_TABLE.id],
        schemaIds: [`${DB_ID}:archive`, `${DB_ID}:tenant_beta`],
        preview: getShardPreview,
      });

      expect(await findActionButton("Group as shards")).toBeInTheDocument();
    });

    it.each([
      {
        name: "tables of two schemas",
        tableIds: [ORDERS_ACME.id, OTHER_SCHEMA_TABLE.id],
        schemaIds: [],
        databaseIds: [],
      },
      {
        name: "tables and a schema",
        tableIds: [ORDERS_ACME.id, ORDERS_BETA.id],
        schemaIds: [`${DB_ID}:tenant_acme`],
        databaseIds: [],
      },
      {
        name: "tables and a database",
        tableIds: [ORDERS_ACME.id, ORDERS_BETA.id],
        schemaIds: [],
        databaseIds: [DB_ID],
      },
      {
        name: "one schema",
        tableIds: [],
        schemaIds: [`${DB_ID}:tenant_acme`],
        databaseIds: [],
      },
      {
        name: "schemas of two databases",
        tableIds: [],
        schemaIds: [`${DB_ID}:tenant_acme`, `${OTHER_DB_ID}:tenant_beta`],
        databaseIds: [],
      },
      {
        name: "schemas and a database",
        tableIds: [],
        schemaIds: [`${DB_ID}:tenant_acme`, `${DB_ID}:tenant_beta`],
        databaseIds: [OTHER_DB_ID],
      },
      {
        name: "schemas and a table of another schema",
        tableIds: [ORDERS_ACME.id],
        schemaIds: [`${DB_ID}:tenant_acme`, `${DB_ID}:tenant_beta`],
        databaseIds: [],
      },
    ])(
      "shows no button for $name",
      async ({ tableIds, schemaIds, databaseIds }) => {
        setup({ tableIds, schemaIds, databaseIds });

        await waitForTablesToLoad(
          databaseIds.length === 0 && schemaIds.length !== 1 ? tableIds : [],
        );
        expect(screen.queryByRole("button")).not.toBeInTheDocument();
      },
    );

    it("disables the button when a selected table is already grouped by hand", async () => {
      setup({
        tableIds: [ORDERS_ACME.id, ORDERS_BETA.id],
        declarations: [
          createMockConformanceDeclaration({
            db_id: DB_ID,
            table_ids: [ORDERS_BETA.id, 50],
          }),
        ],
      });

      const button = await findActionButton("Group as partitioned table");
      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(`conformance-declarations-${DB_ID}`),
        ).toBe(true),
      );
      expect(button).toBeDisabled();
      await userEvent.hover(screen.getByTestId("group-selection-action"));
      expect(
        await screen.findByText("A selected table is already grouped by hand"),
      ).toBeInTheDocument();
    });

    it("disables the button when a selected schema is already grouped by hand", async () => {
      setup({
        schemaIds: [`${DB_ID}:tenant_acme`, `${DB_ID}:tenant_beta`],
        declarations: [
          createMockConformanceDeclaration({
            db_id: DB_ID,
            kind: "SHARD",
            table_ids: [],
            schemas: ["tenant_beta", "tenant_gamma"],
          }),
        ],
        preview: getShardPreview,
      });

      const button = await findActionButton("Group as shards");
      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(`conformance-declarations-${DB_ID}`),
        ).toBe(true),
      );
      expect(button).toBeDisabled();
      await userEvent.hover(screen.getByTestId("group-selection-action"));
      expect(
        await screen.findByText("A selected schema is already grouped by hand"),
      ).toBeInTheDocument();
    });
  });

  describe("partitioned table form", () => {
    const TABLE_IDS = [ORDERS_ACME.id, ORDERS_BETA.id, ORDERS_GAMMA.id];

    it("fills the form from the preview", async () => {
      setup({ tableIds: TABLE_IDS });

      const form = await openForm("Group as partitioned table");
      expect(await findMemberNames(form)).toEqual([
        "orders_acme",
        "orders_beta",
        "orders_gamma",
      ]);
      expect(within(form).getByLabelText("Name")).toHaveValue("orders");
      expect(within(form).getByLabelText("Name pattern")).toHaveValue(
        "orders_{KEY}",
      );
      expect(within(form).getByTestId("key-kind")).toHaveTextContent("Word");
      expect(
        within(form).getByRole("checkbox", {
          name: "Add new tables that match this pattern (1 more table matches now)",
        }),
      ).toBeChecked();
      expect(
        within(form).getByRole("textbox", { name: "Sample partition" }),
      ).toHaveValue("orders_acme");
      expect(getPreviewBodies()[0]).toEqual({
        db_id: DB_ID,
        kind: "PARTITION",
        table_ids: TABLE_IDS,
      });
    });

    it("shows the differences of a member with other columns and says it stays out of the group", async () => {
      setup({ tableIds: TABLE_IDS });

      const form = await openForm("Group as partitioned table");
      await findMemberNames(form);
      const [, , gamma] = within(form).getAllByTestId("grouping-member");
      expect(
        within(gamma).getByText(
          "Its columns differ, so it stays out of the group.",
        ),
      ).toBeInTheDocument();
      expect(
        within(gamma).getByText("+ legal_notes (type/Text)"),
      ).toBeInTheDocument();
      const [acme] = within(form).getAllByTestId("grouping-member");
      expect(
        within(acme).queryByText(/stays out of the group/),
      ).not.toBeInTheDocument();
    });

    it("asks for a new preview when a member is removed, and keeps 2 members", async () => {
      setup({ tableIds: TABLE_IDS });

      const form = await openForm("Group as partitioned table");
      await findMemberNames(form);
      await userEvent.click(
        within(form).getByRole("button", { name: "Remove orders_gamma" }),
      );

      await waitFor(() => {
        expect(getPreviewBodies()).toContainEqual({
          db_id: DB_ID,
          kind: "PARTITION",
          table_ids: [ORDERS_ACME.id, ORDERS_BETA.id],
        });
      });
      expect(await findMemberNames(form)).toEqual([
        "orders_acme",
        "orders_beta",
      ]);
      expect(
        within(form).getByRole("button", { name: "Remove orders_acme" }),
      ).toBeDisabled();
    });

    it("asks for a new preview with the pattern the user types", async () => {
      setup({ tableIds: TABLE_IDS });

      const form = await openForm("Group as partitioned table");
      await findMemberNames(form);
      const patternInput = within(form).getByLabelText("Name pattern");
      await userEvent.clear(patternInput);
      await userEvent.type(patternInput, "orders_{{NUM}");

      await waitFor(() => {
        expect(getPreviewBodies()).toContainEqual({
          db_id: DB_ID,
          kind: "PARTITION",
          table_ids: TABLE_IDS,
          pattern: "orders_{NUM}",
        });
      });
    });

    it("shows the errors of the preview and disables the save", async () => {
      setup({
        tableIds: TABLE_IDS,
        preview: (body) => ({
          ...getPartitionPreview(body),
          errors: ["Tables must be in one schema"],
        }),
      });

      const form = await openForm("Group as partitioned table");
      expect(
        await within(form).findByText("Tables must be in one schema"),
      ).toBeInTheDocument();
      expect(
        within(form).getByRole("button", { name: "Group tables" }),
      ).toBeDisabled();
    });

    it("creates the declaration, clears the selection and opens the sample table of the group", async () => {
      const { onGrouped, getLocation } = setup({ tableIds: TABLE_IDS });

      const form = await openForm("Group as partitioned table");
      await findMemberNames(form);
      await userEvent.clear(within(form).getByLabelText("Name"));
      await userEvent.type(within(form).getByLabelText("Name"), "Orders");
      const saveButton = within(form).getByRole("button", {
        name: "Group tables",
      });
      await waitFor(() => expect(saveButton).toBeEnabled());
      await userEvent.click(saveButton);

      await waitFor(() => {
        expect(getCreateBody()).toEqual({
          db_id: DB_ID,
          kind: "PARTITION",
          name: "Orders",
          pattern: "orders_{KEY}",
          auto_add: true,
          table_ids: TABLE_IDS,
          sample_table_id: ORDERS_ACME.id,
        });
      });
      expect(
        await within(screen.getByTestId("undo-list")).findByText(
          "Tables grouped as a partitioned table",
        ),
      ).toBeInTheDocument();
      await waitFor(() => expect(onGrouped).toHaveBeenCalledTimes(1));
      const location = getLocation();
      expect(`${location?.pathname}${location?.search}`).toBe(
        Urls.dataStudioData({
          databaseId: DB_ID,
          schemaName: "public",
          tableId: ORDERS_BETA.id,
          groupId: GROUP.id,
        }),
      );
    });

    it("shows the message of a rejected save in the form", async () => {
      const { onGrouped } = setup({
        tableIds: TABLE_IDS,
        createResponse: {
          status: 400,
          body: { message: "orders_beta is already in another declaration" },
        },
      });

      const form = await openForm("Group as partitioned table");
      await findMemberNames(form);
      const saveButton = within(form).getByRole("button", {
        name: "Group tables",
      });
      await waitFor(() => expect(saveButton).toBeEnabled());
      await userEvent.click(saveButton);

      expect(
        await within(form).findByText(
          "orders_beta is already in another declaration",
        ),
      ).toBeInTheDocument();
      expect(onGrouped).not.toHaveBeenCalled();
    });

    it("says that the user needs permission on all tables when the save is forbidden", async () => {
      setup({ tableIds: TABLE_IDS, createResponse: { status: 403 } });

      const form = await openForm("Group as partitioned table");
      await findMemberNames(form);
      const saveButton = within(form).getByRole("button", {
        name: "Group tables",
      });
      await waitFor(() => expect(saveButton).toBeEnabled());
      await userEvent.click(saveButton);

      expect(
        await within(form).findByText(
          "You need permission to edit the metadata of all these tables to group them.",
        ),
      ).toBeInTheDocument();
    });
  });

  describe("shards form", () => {
    const SCHEMA_IDS = [`${DB_ID}:tenant_acme`, `${DB_ID}:tenant_beta`];

    it("fills the form from the preview", async () => {
      setup({ schemaIds: SCHEMA_IDS, preview: getShardPreview });

      const form = await openForm("Group as shards");
      expect(await findMemberNames(form)).toEqual([
        "tenant_acme",
        "tenant_beta",
      ]);
      expect(within(form).getByLabelText("Name")).toHaveValue("tenant");
      expect(within(form).getByLabelText("Schema pattern")).toHaveValue(
        "tenant_*",
      );
      expect(
        within(form).getByRole("checkbox", {
          name: "Add new schemas that match this pattern (2 more schemas match now)",
        }),
      ).toBeChecked();
      expect(
        within(form).getByRole("textbox", { name: "Sample shard" }),
      ).toHaveValue("tenant_beta");
      const summary = within(form).getByTestId("shard-tables-summary");
      expect(summary).toHaveTextContent(
        "2 tables are the same in all shards, 1 differ",
      );
      expect(within(summary).getByText("audit_log")).toBeInTheDocument();
      expect(getPreviewBodies()[0]).toEqual({
        db_id: DB_ID,
        kind: "SHARD",
        schemas: ["tenant_acme", "tenant_beta"],
      });
    });

    it("creates the declaration and opens the first table group of the shards", async () => {
      const { onGrouped, getLocation } = setup({
        schemaIds: SCHEMA_IDS,
        preview: getShardPreview,
        createResponse: createMockConformanceDeclaration({
          db_id: DB_ID,
          kind: "SHARD",
          group_ids: [GROUP.id],
        }),
      });

      const form = await openForm("Group as shards");
      await findMemberNames(form);
      const saveButton = within(form).getByRole("button", {
        name: "Group schemas",
      });
      await waitFor(() => expect(saveButton).toBeEnabled());
      await userEvent.click(saveButton);

      await waitFor(() => {
        expect(getCreateBody()).toEqual({
          db_id: DB_ID,
          kind: "SHARD",
          name: "tenant",
          pattern: "tenant_*",
          auto_add: true,
          schemas: ["tenant_acme", "tenant_beta"],
          sample_schema: "tenant_beta",
        });
      });
      await waitFor(() => expect(onGrouped).toHaveBeenCalledTimes(1));
      expect(
        within(screen.getByTestId("undo-list")).getByText(
          "Schemas grouped as shards",
        ),
      ).toBeInTheDocument();
      const location = getLocation();
      expect(`${location?.pathname}${location?.search}`).toBe(
        Urls.dataStudioData({
          databaseId: DB_ID,
          schemaName: "public",
          tableId: ORDERS_BETA.id,
          groupId: GROUP.id,
        }),
      );
    });
  });
});
