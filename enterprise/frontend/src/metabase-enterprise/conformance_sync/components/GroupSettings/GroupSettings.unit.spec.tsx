import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupConformanceDeclarationEndpoint,
  setupConformanceGroupEndpoint,
  setupDeleteConformanceDeclarationEndpoint,
  setupPreviewConformanceDeclarationEndpoint,
  setupUpdateConformanceCloseRuleEndpoint,
  setupUpdateConformanceDeclarationEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import * as Urls from "metabase/urls";
import type {
  ConformanceDeclaration,
  ConformanceGroupDetails,
} from "metabase-types/api";
import {
  createMockConformanceDeclaration,
  createMockConformanceDeclarationPreview,
  createMockConformanceGroupDetails,
  createMockConformanceGroupTable,
  createMockConformancePartitionPreviewMember,
} from "metabase-types/api/mocks";

import { GroupSettings } from "./GroupSettings";

const GROUP_ID = 1;

const createGroup = (opts?: Partial<ConformanceGroupDetails>) =>
  createMockConformanceGroupDetails({
    id: GROUP_ID,
    axis: "PARTITION",
    schema_scope: "INTRA_SCHEMA",
    name_template: "events_{DATE}",
    member_count: 30,
    canonical_table_id: 302,
    canonical_schema: "analytics",
    schema: "analytics",
    ordered_parameter: "DATE",
    close_rule: null,
    open_count: 30,
    tables: [
      createMockConformanceGroupTable({
        id: 301,
        schema: "analytics",
        name: "events_2026_11_01",
      }),
      createMockConformanceGroupTable({
        id: 302,
        schema: "analytics",
        name: "events_2026_11_02",
      }),
    ],
    ...opts,
  });

const DECLARATION = createMockConformanceDeclaration({
  id: 7,
  db_id: 3,
  kind: "PARTITION",
  name: "Events by day",
  schema: "analytics",
  pattern: "events_{DATE}",
  auto_add: true,
  table_ids: [301, 302],
  sample_table_id: 302,
  group_ids: [GROUP_ID],
});

const DECLARATION_PREVIEW = createMockConformanceDeclarationPreview({
  name: "events",
  schema: "analytics",
  pattern: "events_{DATE}",
  key_kind: "DATE",
  members: [
    createMockConformancePartitionPreviewMember({
      table_id: 301,
      schema: "analytics",
      name: "events_2026_11_01",
    }),
    createMockConformancePartitionPreviewMember({
      table_id: 302,
      schema: "analytics",
      name: "events_2026_11_02",
    }),
  ],
  sample_table_id: 302,
});

type SetupOpts = {
  group?: ConformanceGroupDetails;
  variant?: "card" | "section";
  updateStatus?: number;
  declaration?: ConformanceDeclaration;
};

function setup({
  group = createGroup(),
  variant = "card",
  updateStatus,
  declaration,
}: SetupOpts = {}) {
  setupConformanceGroupEndpoint(group);
  setupUpdateConformanceCloseRuleEndpoint(
    group.id,
    updateStatus != null ? { status: updateStatus } : group,
  );
  if (declaration != null) {
    setupConformanceDeclarationEndpoint(declaration);
    setupPreviewConformanceDeclarationEndpoint(DECLARATION_PREVIEW);
    setupUpdateConformanceDeclarationEndpoint(declaration.id, declaration);
    setupDeleteConformanceDeclarationEndpoint(declaration.id);
  }

  const { router } = renderWithProviders(
    <>
      <GroupSettings groupId={group.id} variant={variant} />
      <UndoListing />
    </>,
    { withRouter: true },
  );

  return { getLocation: () => router?.location };
}

function getRequestBody(name: string): unknown {
  const call = fetchMock.callHistory.lastCall(name);
  const body: unknown = JSON.parse(String(call?.options.body));
  return body;
}

async function findSettings() {
  return screen.findByTestId("group-settings");
}

function getCloseRuleRequestBodies(): unknown[] {
  return fetchMock.callHistory
    .calls(`conformance-close-rule-${GROUP_ID}`)
    .map((call) => {
      const body: unknown = JSON.parse(String(call.options.body));
      return body;
    });
}

async function assertCloseRuleRequestBodies(expected: unknown[]) {
  await waitFor(() => {
    expect(getCloseRuleRequestBodies()).toEqual(expected);
  });
}

async function assertToast(message: string) {
  await waitFor(() => {
    expect(
      within(screen.getByTestId("undo-list")).getByText(message),
    ).toBeInTheDocument();
  });
}

describe("GroupSettings", () => {
  it("shows the title, the Name Template, what the table stands for and the sample partition", async () => {
    setup();

    const settings = await findSettings();
    expect(within(settings).getByText("Partitioned table")).toBeInTheDocument();
    expect(within(settings).getByLabelText("Name template")).toHaveTextContent(
      "events_{DATE}",
    );
    expect(within(settings).getByLabelText("Stands for")).toHaveTextContent(
      "30 partitions in analytics",
    );
    expect(
      within(settings).getByLabelText("Sample partition"),
    ).toHaveTextContent("events_2026_11_02");
  });

  it("counts the shards of a partitioned table across schemas", async () => {
    setup({
      group: createGroup({
        schema_scope: "CROSS_SCHEMA",
        schema: null,
        member_count: 3,
        tables: [
          createMockConformanceGroupTable({ id: 301, schema: "tenant_a" }),
          createMockConformanceGroupTable({ id: 302, schema: "tenant_b" }),
          createMockConformanceGroupTable({ id: 303, schema: "tenant_b" }),
        ],
      }),
    });

    expect(
      within(await findSettings()).getByLabelText("Stands for"),
    ).toHaveTextContent("3 partitions in 2 shards");
  });

  it("has no close setting when the Name Template has no ordered parameter", async () => {
    setup({ group: createGroup({ ordered_parameter: null }) });

    const settings = await findSettings();
    expect(
      within(settings).getByLabelText("Name template"),
    ).toBeInTheDocument();
    expect(
      within(settings).queryByRole("checkbox", { name: "Close partitions?" }),
    ).not.toBeInTheDocument();
    expect(
      within(settings).queryByRole("textbox", { name: "Keep open" }),
    ).not.toBeInTheDocument();
    expect(
      within(settings).queryByText("Takes effect at the next sync."),
    ).not.toBeInTheDocument();
  });

  it.each(["card", "section"] as const)(
    "shows disabled controls with the default rule without a rule (%s)",
    async (variant) => {
      setup({ variant });

      const settings = await findSettings();
      expect(
        within(settings).getByRole("checkbox", { name: "Close partitions?" }),
      ).not.toBeChecked();
      expect(
        within(settings).getByText(
          "A closed partition is full. Sync does not read it again.",
        ),
      ).toBeInTheDocument();
      expect(
        within(settings).getByRole("textbox", { name: "Keep open" }),
      ).toBeDisabled();
      expect(
        within(settings).getByRole("textbox", { name: "Keep open" }),
      ).toHaveValue("Look-back window");
      expect(within(settings).getByLabelText("Days")).toBeDisabled();
      expect(within(settings).getByLabelText("Days")).toHaveValue("7");
      expect(
        within(settings).getByText("Takes effect at the next sync."),
      ).toBeInTheDocument();
    },
  );

  it("enables the controls when the group has a rule", async () => {
    setup({
      group: createGroup({ close_rule: { mode: "LAST_N", value: 5 } }),
    });

    const settings = await findSettings();
    expect(
      within(settings).getByRole("checkbox", { name: "Close partitions?" }),
    ).toBeChecked();
    expect(
      within(settings).getByRole("textbox", { name: "Keep open" }),
    ).toBeEnabled();
    expect(
      within(settings).getByRole("textbox", { name: "Keep open" }),
    ).toHaveValue("Newest partitions");
    expect(within(settings).getByLabelText("Partitions")).toBeEnabled();
    expect(within(settings).getByLabelText("Partitions")).toHaveValue("5");
  });

  it.each([
    { orderedParameter: "DATE", rule: { mode: "LOOKBACK", value: 7 } },
    { orderedParameter: "YYYY_MM", rule: { mode: "LOOKBACK", value: 3 } },
    { orderedParameter: "NUM", rule: { mode: "LAST_N", value: 3 } },
  ] as const)(
    "saves the default rule for $orderedParameter when the box is checked",
    async ({ orderedParameter, rule }) => {
      setup({ group: createGroup({ ordered_parameter: orderedParameter }) });

      await userEvent.click(
        within(await findSettings()).getByRole("checkbox", {
          name: "Close partitions?",
        }),
      );

      await assertCloseRuleRequestBodies([rule]);
      await assertToast("Closed partitions updated");
    },
  );

  it("removes the rule when the box is unchecked", async () => {
    setup({
      group: createGroup({ close_rule: { mode: "LOOKBACK", value: 7 } }),
    });

    await userEvent.click(
      within(await findSettings()).getByRole("checkbox", {
        name: "Close partitions?",
      }),
    );

    await assertCloseRuleRequestBodies([{ mode: null }]);
    await assertToast("All partitions are open");
  });

  it("saves a new mode", async () => {
    setup({
      group: createGroup({ close_rule: { mode: "LOOKBACK", value: 7 } }),
    });

    await userEvent.click(
      within(await findSettings()).getByRole("textbox", { name: "Keep open" }),
    );
    await userEvent.click(
      await screen.findByRole("option", { name: "Newest partitions" }),
    );

    await assertCloseRuleRequestBodies([{ mode: "LAST_N", value: 7 }]);
  });

  it("saves a new value on blur, and ignores a value that is not a positive integer", async () => {
    setup({
      group: createGroup({ close_rule: { mode: "LOOKBACK", value: 7 } }),
    });

    const input = within(await findSettings()).getByLabelText("Days");
    await userEvent.clear(input);
    await userEvent.tab();
    expect(input).toHaveValue("7");

    await userEvent.clear(input);
    await userEvent.type(input, "14");
    expect(getCloseRuleRequestBodies()).toEqual([]);
    await userEvent.tab();

    await assertCloseRuleRequestBodies([{ mode: "LOOKBACK", value: 14 }]);
  });

  it("does not offer the look-back window for a number in the name", async () => {
    setup({
      group: createGroup({
        ordered_parameter: "NUM",
        close_rule: { mode: "LAST_N", value: 3 },
      }),
    });

    await userEvent.click(
      within(await findSettings()).getByRole("textbox", { name: "Keep open" }),
    );

    expect(
      await screen.findByRole("option", { name: "Newest partitions" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("option", { name: "Look-back window" }),
    ).not.toBeInTheDocument();
  });

  it.each([
    { orderedParameter: "DATE", mode: "LOOKBACK", unit: "Days" },
    { orderedParameter: "YYYY_MM", mode: "LOOKBACK", unit: "Months" },
    { orderedParameter: "DATE", mode: "LAST_N", unit: "Partitions" },
    { orderedParameter: "NUM", mode: "LAST_N", unit: "Partitions" },
  ] as const)(
    "labels the number $unit for $mode with $orderedParameter",
    async ({ orderedParameter, mode, unit }) => {
      setup({
        group: createGroup({
          ordered_parameter: orderedParameter,
          close_rule: { mode, value: 4 },
        }),
      });

      expect(within(await findSettings()).getByLabelText(unit)).toHaveValue(
        "4",
      );
    },
  );

  it("says that the user needs permission on all tables when the save is forbidden", async () => {
    setup({ updateStatus: 403 });

    await userEvent.click(
      within(await findSettings()).getByRole("checkbox", {
        name: "Close partitions?",
      }),
    );

    await assertToast(
      "You need permission to edit the metadata of all partitions of this table",
    );
  });

  it("reports any other failed save", async () => {
    setup({ updateStatus: 500 });

    await userEvent.click(
      within(await findSettings()).getByRole("checkbox", {
        name: "Close partitions?",
      }),
    );

    await assertToast("Failed to update closed partitions");
  });

  it("shows the title, the shard count and the sample shard of a table in a sharded schema", async () => {
    setup({
      group: createGroup({
        axis: "SHARD",
        schema_scope: "CROSS_SCHEMA",
        name_template: "customers",
        schema: null,
        member_count: 8,
        ordered_parameter: null,
        canonical_table_id: 312,
        canonical_schema: "tenant_beta",
        tables: [
          createMockConformanceGroupTable({ id: 311, schema: "tenant_acme" }),
          createMockConformanceGroupTable({ id: 312, schema: "tenant_beta" }),
        ],
      }),
    });

    const settings = await findSettings();
    expect(
      within(settings).getByText("Table in a sharded schema"),
    ).toBeInTheDocument();
    expect(within(settings).getByLabelText("Stands for")).toHaveTextContent(
      "8 shards",
    );
    expect(within(settings).getByLabelText("Sample shard")).toHaveTextContent(
      "tenant_beta",
    );
    expect(
      within(settings).queryByLabelText("Sample partition"),
    ).not.toBeInTheDocument();
  });

  it("has no grouping actions for a group that sync made on its own", async () => {
    setup();

    const settings = await findSettings();
    expect(within(settings).getByLabelText("Stands for")).toBeInTheDocument();
    expect(
      within(settings).queryByText("Grouped by hand"),
    ).not.toBeInTheDocument();
    expect(
      within(settings).queryByRole("button", { name: "Edit grouping" }),
    ).not.toBeInTheDocument();
  });

  describe.each([
    {
      variant: "card",
      getUrl: (params: Parameters<typeof Urls.dataStudioData>[0]) =>
        Urls.dataStudioData(params),
    },
    {
      variant: "section",
      getUrl: (params: Parameters<typeof Urls.dataModel>[0]) =>
        Urls.dataModel(params),
    },
  ] as const)("grouped by hand ($variant)", ({ variant, getUrl }) => {
    const group = createGroup({ declaration_id: DECLARATION.id });

    it("says the group was grouped by hand and offers to edit or ungroup", async () => {
      setup({ group, variant, declaration: DECLARATION });

      const settings = await findSettings();
      expect(within(settings).getByText("Grouped by hand")).toBeInTheDocument();
      expect(
        await within(settings).findByRole("button", { name: "Edit grouping" }),
      ).toBeEnabled();
      expect(
        within(settings).getByRole("button", { name: "Ungroup" }),
      ).toBeEnabled();
    });

    it("edits the grouping in the form filled from the declaration", async () => {
      const { getLocation } = setup({
        group,
        variant,
        declaration: DECLARATION,
      });

      const editButton = await within(await findSettings()).findByRole(
        "button",
        { name: "Edit grouping" },
      );
      await waitFor(() => expect(editButton).toBeEnabled());
      await userEvent.click(editButton);

      const form = await screen.findByTestId("grouping-form");
      expect(within(form).getByLabelText("Name")).toHaveValue("Events by day");
      expect(within(form).getByLabelText("Name pattern")).toHaveValue(
        "events_{DATE}",
      );
      expect(await within(form).findByText("Date")).toBeInTheDocument();
      expect(
        within(form)
          .getAllByTestId("grouping-member-name")
          .map((member) => member.textContent),
      ).toEqual(["events_2026_11_01", "events_2026_11_02"]);

      const nameInput = within(form).getByLabelText("Name");
      await userEvent.clear(nameInput);
      await userEvent.type(nameInput, "Daily events");
      const saveButton = within(form).getByRole("button", { name: "Save" });
      await waitFor(() => expect(saveButton).toBeEnabled());
      await userEvent.click(saveButton);

      await waitFor(() => {
        expect(
          getRequestBody(`conformance-declaration-update-${DECLARATION.id}`),
        ).toEqual({
          name: "Daily events",
          pattern: "events_{DATE}",
          auto_add: true,
          table_ids: [301, 302],
          sample_table_id: 302,
        });
      });
      await assertToast("Grouping updated");
      await waitFor(() => {
        const location = getLocation();
        expect(`${location?.pathname}${location?.search}`).toBe(
          getUrl({
            databaseId: DECLARATION.db_id,
            schemaName: "analytics",
            tableId: 302,
            groupId: GROUP_ID,
          }),
        );
      });
    });

    it("ungroups after a confirmation and opens the table without the group", async () => {
      const { getLocation } = setup({
        group,
        variant,
        declaration: DECLARATION,
      });

      const ungroupButton = await within(await findSettings()).findByRole(
        "button",
        { name: "Ungroup" },
      );
      await waitFor(() => expect(ungroupButton).toBeEnabled());
      await userEvent.click(ungroupButton);
      expect(
        await screen.findByText("Ungroup these tables?"),
      ).toBeInTheDocument();
      expect(
        fetchMock.callHistory.called(
          `conformance-declaration-delete-${DECLARATION.id}`,
        ),
      ).toBe(false);

      await userEvent.click(
        within(screen.getByRole("dialog")).getByRole("button", {
          name: "Ungroup",
        }),
      );

      await waitFor(() => {
        expect(
          fetchMock.callHistory.calls(
            `conformance-declaration-delete-${DECLARATION.id}`,
          ),
        ).toHaveLength(1);
      });
      await assertToast("Tables ungrouped");
      await waitFor(() => {
        const location = getLocation();
        expect(`${location?.pathname}${location?.search}`).toBe(
          getUrl({
            databaseId: DECLARATION.db_id,
            schemaName: "analytics",
            tableId: 302,
          }),
        );
      });
    });
  });
});
