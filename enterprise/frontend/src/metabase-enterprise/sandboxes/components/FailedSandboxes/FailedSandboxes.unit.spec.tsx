import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupFailedSandboxesEndpoint } from "__support__/server-mocks";
import {
  createMockAdminState,
  createMockPermissionsState,
} from "__support__/state/admin";
import {
  type RenderWithProvidersOptions,
  act,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import { permissionApi } from "metabase/api";
import { LOAD_DATA_PERMISSIONS } from "metabase/permissions";
import {
  type FailedSandboxScope,
  PLUGIN_REDUCERS,
  reinitialize,
} from "metabase/plugins";
import type {
  FailedSandbox,
  FieldsPermissions,
  GroupId,
  GroupTableAccessPolicyWrite,
  GroupsPermissions,
  PermissionEntityId,
} from "metabase-types/api";
import { DataPermission, DataPermissionValue } from "metabase-types/api";
import { createMockFailedSandbox } from "metabase-types/api/mocks";

import sandboxingReducer, { updatePolicy } from "../../actions";

import {
  FailedSandboxCellMark,
  FailedSandboxSidebarMark,
  FailedSandboxesNotice,
} from "./FailedSandboxes";

const SALES_ORDERS = createMockFailedSandbox({
  id: 1,
  group_id: 2,
  group_name: "Sales",
  table_id: 10,
  table_name: "Orders",
  database_id: 1,
  schema: "PUBLIC",
});

const SALES_PEOPLE = createMockFailedSandbox({
  id: 2,
  group_id: 2,
  group_name: "Sales",
  table_id: 11,
  table_name: "People",
  database_id: 1,
  schema: "PUBLIC",
});

const SUPPORT_ORDERS = createMockFailedSandbox({
  id: 3,
  group_id: 3,
  group_name: "Support",
  table_id: 10,
  table_name: "Orders",
  database_id: 1,
  schema: "PUBLIC",
});

const ORDERS_ENTITY: PermissionEntityId = {
  databaseId: 1,
  schemaName: "PUBLIC",
  tableId: 10,
};

interface CellSetupOpts {
  sandboxes: FailedSandbox[];
  groupId: GroupId;
  entityId: PermissionEntityId;
  permission?: DataPermission;
  value?: DataPermissionValue;
  view?: "database" | "group";
}

const setupCell = ({
  sandboxes,
  groupId,
  entityId,
  permission = DataPermission.VIEW_DATA,
  value = DataPermissionValue.SANDBOXED,
  view = "database",
}: CellSetupOpts) => {
  setupFailedSandboxesEndpoint(sandboxes);
  return renderWithProviders(
    <FailedSandboxCellMark
      groupId={groupId}
      entityId={entityId}
      permission={permission}
      value={value}
      view={view}
    />,
  );
};

interface SidebarSetupOpts {
  sandboxes: FailedSandbox[];
  scope: FailedSandboxScope;
  storeInitialState?: RenderWithProvidersOptions["storeInitialState"];
}

const setupSidebar = ({
  sandboxes,
  scope,
  storeInitialState,
}: SidebarSetupOpts) => {
  setupFailedSandboxesEndpoint(sandboxes);
  return renderWithProviders(<FailedSandboxSidebarMark {...scope} />, {
    storeInitialState,
  });
};

interface NoticeSetupOpts {
  sandboxes: FailedSandbox[];
}

const setupNotice = ({ sandboxes }: NoticeSetupOpts) => {
  setupFailedSandboxesEndpoint(sandboxes);
  return renderWithProviders(<FailedSandboxesNotice />);
};

const waitForFailedSandboxes = () =>
  waitFor(() =>
    expect(fetchMock.callHistory.called("path:/api/mt/gtap/failed")).toBe(true),
  );

const createFailedSandboxes = (count: number) =>
  Array.from({ length: count }, (_, index) =>
    createMockFailedSandbox({
      id: index + 1,
      table_id: index + 1,
      table_name: `Table ${index + 1}`,
    }),
  );

type TestStore = ReturnType<typeof renderWithProviders>["store"];

const stageWrite = (store: TestStore, write: GroupTableAccessPolicyWrite) =>
  act(() => {
    store.dispatch(updatePolicy(write));
  });

const stageFix = (
  store: TestStore,
  { group_id, table_id }: Pick<FailedSandbox, "group_id" | "table_id">,
) =>
  stageWrite(store, {
    group_id,
    table_id,
    dataset_query: null,
    attribute_remappings: {},
  });

const discardStagedChanges = (store: TestStore) =>
  act(() => {
    store.dispatch({
      type: LOAD_DATA_PERMISSIONS,
      payload: { groups: {}, revision: 1 },
    });
  });

beforeAll(() => {
  PLUGIN_REDUCERS.sandboxingPlugin = sandboxingReducer;
});

afterAll(() => {
  reinitialize();
});

describe("FailedSandboxCellMark", () => {
  it("marks a failed sandbox's cell and explains it in a tooltip", async () => {
    setupCell({
      sandboxes: [SALES_ORDERS],
      groupId: 2,
      entityId: ORDERS_ENTITY,
    });

    const label = await screen.findByText("Blocked: needs a query");
    await userEvent.hover(label);

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Sales can’t see Orders: this sandbox has a broken query and must be recreated. Click to fix it.",
    );
  });

  it("opens the sandbox from the database view", async () => {
    setupCell({
      sandboxes: [SALES_ORDERS],
      groupId: 2,
      entityId: ORDERS_ENTITY,
    });

    expect(
      await screen.findByRole("link", { name: /Blocked: needs a query/ }),
    ).toHaveAttribute(
      "href",
      "/admin/permissions/data/database/1/schema/PUBLIC/table/10/segmented/group/2",
    );
  });

  it("opens the sandbox from the group view", async () => {
    setupCell({
      sandboxes: [SALES_ORDERS],
      groupId: 2,
      entityId: ORDERS_ENTITY,
      view: "group",
    });

    expect(
      await screen.findByRole("link", { name: /Blocked: needs a query/ }),
    ).toHaveAttribute(
      "href",
      "/admin/permissions/data/group/2/database/1/schema/PUBLIC/10/segmented",
    );
  });

  it("leaves a healthy sandbox's cell as it is", async () => {
    setupCell({
      sandboxes: [SUPPORT_ORDERS],
      groupId: 2,
      entityId: ORDERS_ENTITY,
    });
    await waitForFailedSandboxes();

    expect(
      screen.queryByText("Blocked: needs a query"),
    ).not.toBeInTheDocument();
    expect(screen.queryByText(/broken quer/)).not.toBeInTheDocument();
  });

  it("marks only the View data column", async () => {
    setupCell({
      sandboxes: [SALES_ORDERS],
      groupId: 2,
      entityId: ORDERS_ENTITY,
      permission: DataPermission.CREATE_QUERIES,
    });
    await waitForFailedSandboxes();

    expect(
      screen.queryByText("Blocked: needs a query"),
    ).not.toBeInTheDocument();
  });

  it("leaves the cell unmarked once it is changed from row and column security", async () => {
    setupCell({
      sandboxes: [SALES_ORDERS],
      groupId: 2,
      entityId: ORDERS_ENTITY,
      value: DataPermissionValue.BLOCKED,
    });
    await waitForFailedSandboxes();

    expect(
      screen.queryByText("Blocked: needs a query"),
    ).not.toBeInTheDocument();
  });

  it("unmarks a cell once a fix is staged, and marks it again when the change is discarded", async () => {
    const { store } = setupCell({
      sandboxes: [SALES_ORDERS],
      groupId: 2,
      entityId: ORDERS_ENTITY,
    });
    expect(
      await screen.findByText("Blocked: needs a query"),
    ).toBeInTheDocument();

    stageFix(store, SALES_ORDERS);
    expect(
      screen.queryByText("Blocked: needs a query"),
    ).not.toBeInTheDocument();

    discardStagedChanges(store);
    expect(screen.getByText("Blocked: needs a query")).toBeInTheDocument();
  });

  it("keeps the mark when only the remappings are staged", async () => {
    const { store } = setupCell({
      sandboxes: [SALES_ORDERS],
      groupId: 2,
      entityId: ORDERS_ENTITY,
    });
    await screen.findByText("Blocked: needs a query");

    stageWrite(store, {
      group_id: SALES_ORDERS.group_id,
      table_id: SALES_ORDERS.table_id,
      attribute_remappings: {},
    });

    expect(screen.getByText("Blocked: needs a query")).toBeInTheDocument();
  });

  it("does not count a staged fix in a roll-up", async () => {
    const { store } = setupCell({
      sandboxes: [SALES_ORDERS, SALES_PEOPLE],
      groupId: 2,
      entityId: { databaseId: 1 },
    });
    expect(
      await screen.findByText("2 sandboxes have broken queries"),
    ).toBeInTheDocument();

    stageFix(store, SALES_ORDERS);

    expect(
      screen.getByText("1 sandbox has a broken query"),
    ).toBeInTheDocument();
  });

  it("counts the failed sandboxes of a group under a database, naming their tables", async () => {
    setupCell({
      sandboxes: [SALES_ORDERS, SALES_PEOPLE, SUPPORT_ORDERS],
      groupId: 2,
      entityId: { databaseId: 1 },
      value: DataPermissionValue.CONTROLLED,
    });

    const rollUp = await screen.findByText("2 sandboxes have broken queries");
    await userEvent.hover(rollUp);

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Blocked until fixed: Orders, People",
    );
  });

  it("counts a single failed sandbox under a schema in the singular", async () => {
    setupCell({
      sandboxes: [SALES_ORDERS, SUPPORT_ORDERS],
      groupId: 3,
      entityId: { databaseId: 1, schemaName: "PUBLIC" },
      value: DataPermissionValue.CONTROLLED,
    });

    expect(
      await screen.findByText("1 sandbox has a broken query"),
    ).toBeInTheDocument();
  });

  it("does not count failed sandboxes in another schema", async () => {
    setupCell({
      sandboxes: [SALES_ORDERS],
      groupId: 2,
      entityId: { databaseId: 1, schemaName: "OTHER" },
    });
    await waitForFailedSandboxes();

    expect(screen.queryByText(/broken quer/)).not.toBeInTheDocument();
  });
});

describe("FailedSandboxSidebarMark", () => {
  it("counts a group's failed sandboxes", async () => {
    setupSidebar({
      sandboxes: [SALES_ORDERS, SALES_PEOPLE, SUPPORT_ORDERS],
      scope: { groupId: 2 },
    });

    expect(
      await screen.findByLabelText("2 sandboxes have broken queries"),
    ).toBeInTheDocument();
  });

  it("counts the failed sandboxes of every group on a table", async () => {
    setupSidebar({
      sandboxes: [SALES_ORDERS, SALES_PEOPLE, SUPPORT_ORDERS],
      scope: { entityId: ORDERS_ENTITY },
    });

    expect(
      await screen.findByLabelText("2 sandboxes have broken queries"),
    ).toBeInTheDocument();
  });

  it("does not count a staged fix", async () => {
    const { store } = setupSidebar({
      sandboxes: [SALES_ORDERS],
      scope: { groupId: 2 },
    });
    expect(
      await screen.findByLabelText("1 sandbox has a broken query"),
    ).toBeInTheDocument();

    stageFix(store, SALES_ORDERS);

    expect(
      screen.queryByLabelText("1 sandbox has a broken query"),
    ).not.toBeInTheDocument();
  });

  it("does not count a sandbox whose table is staged to leave row and column security", async () => {
    const getGraph = (ordersValue: FieldsPermissions): GroupsPermissions => ({
      2: {
        1: {
          [DataPermission.VIEW_DATA]: {
            PUBLIC: {
              10: ordersValue,
              11: DataPermissionValue.SANDBOXED,
            },
          },
        },
      },
    });
    setupSidebar({
      sandboxes: [SALES_ORDERS, SALES_PEOPLE],
      scope: { groupId: 2 },
      storeInitialState: {
        admin: createMockAdminState({
          permissions: createMockPermissionsState({
            originalDataPermissions: getGraph(DataPermissionValue.SANDBOXED),
            dataPermissions: getGraph(DataPermissionValue.BLOCKED),
          }),
        }),
      },
    });

    expect(
      await screen.findByLabelText("1 sandbox has a broken query"),
    ).toBeInTheDocument();
  });

  it("is absent when nothing under the entry failed", async () => {
    setupSidebar({
      sandboxes: [SALES_ORDERS],
      scope: { entityId: { databaseId: 2 } },
    });
    await waitForFailedSandboxes();

    expect(screen.queryByLabelText(/broken quer/)).not.toBeInTheDocument();
  });
});

describe("FailedSandboxesNotice", () => {
  it("is absent when no sandbox failed", async () => {
    setupNotice({ sandboxes: [] });
    await waitForFailedSandboxes();

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("names a single failed sandbox in the singular", async () => {
    setupNotice({ sandboxes: [SALES_ORDERS] });

    const notice = await screen.findByRole("alert");
    expect(notice).toHaveTextContent("1 sandbox has a broken query");
    expect(notice).toHaveTextContent(
      "Sandboxes now hold their own queries, rather than using a card's query. An error occurred during query conversion for 1 sandbox.",
    );
    expect(
      screen.getByRole("link", { name: "Sales on Orders" }),
    ).toHaveAttribute(
      "href",
      "/admin/permissions/data/database/1/schema/PUBLIC/table/10/segmented/group/2",
    );
    expect(notice).not.toHaveTextContent(/more/);
  });

  it("links to the first five failed sandboxes and counts the rest", async () => {
    setupNotice({ sandboxes: createFailedSandboxes(7) });

    const notice = await screen.findByRole("alert");
    expect(notice).toHaveTextContent("7 sandboxes have broken queries");
    expect(notice).toHaveTextContent(
      "An error occurred during query conversion for 7 sandboxes.",
    );
    expect(screen.getAllByRole("link").map((link) => link.textContent)).toEqual(
      [
        "Sales on Table 1",
        "Sales on Table 2",
        "Sales on Table 3",
        "Sales on Table 4",
        "Sales on Table 5",
      ],
    );
    expect(notice).toHaveTextContent("and 2 more");
  });

  it("counts and links only the sandboxes without a staged fix", async () => {
    const sandboxes = createFailedSandboxes(7);
    const { store } = setupNotice({ sandboxes });
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "7 sandboxes have broken queries",
    );

    stageFix(store, sandboxes[0]);
    stageFix(store, sandboxes[2]);

    await waitFor(() =>
      expect(screen.getByRole("alert")).toHaveTextContent(
        "5 sandboxes have broken queries",
      ),
    );
    const notice = screen.getByRole("alert");
    expect(notice).toHaveTextContent(
      "An error occurred during query conversion for 5 sandboxes.",
    );
    expect(screen.getAllByRole("link").map((link) => link.textContent)).toEqual(
      [
        "Sales on Table 2",
        "Sales on Table 4",
        "Sales on Table 5",
        "Sales on Table 6",
        "Sales on Table 7",
      ],
    );
    expect(notice).not.toHaveTextContent(/more/);

    discardStagedChanges(store);

    await waitFor(() =>
      expect(screen.getByRole("alert")).toHaveTextContent(
        "7 sandboxes have broken queries",
      ),
    );
    expect(screen.getByRole("alert")).toHaveTextContent("and 2 more");
  });

  it("is absent when every failed sandbox has a staged fix", async () => {
    const { store } = setupNotice({ sandboxes: [SALES_ORDERS] });
    await screen.findByRole("alert");

    stageFix(store, SALES_ORDERS);

    await waitFor(() =>
      expect(screen.queryByRole("alert")).not.toBeInTheDocument(),
    );
  });

  it("clears once the permissions are saved with the sandbox fixed", async () => {
    const { store } = setupNotice({ sandboxes: [SALES_ORDERS] });
    expect(await screen.findByRole("alert")).toBeInTheDocument();

    setupFailedSandboxesEndpoint([]);
    fetchMock.put("path:/api/permissions/graph", { groups: {}, revision: 2 });
    await store.dispatch(
      permissionApi.endpoints.updatePermissionsGraph.initiate({
        groups: {},
        revision: 1,
      }),
    );

    await waitFor(() =>
      expect(screen.queryByRole("alert")).not.toBeInTheDocument(),
    );
  });
});
