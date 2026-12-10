import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGroupTableAccessPoliciesEndpoint,
  setupGroupsEndpoint,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { permissionApi } from "metabase/api";
import {
  LOAD_DATA_PERMISSIONS,
  UPDATE_DATA_PERMISSION,
} from "metabase/permissions";
import { PLUGIN_REDUCERS, reinitialize } from "metabase/plugins";
import type {
  GroupId,
  GroupTableAccessPolicy,
  GroupTableAccessPolicyWrite,
  PermissionEntityId,
} from "metabase-types/api";
import {
  DataPermission,
  DataPermissionType,
  DataPermissionValue,
} from "metabase-types/api";
import {
  createMockDatabase,
  createMockGroup,
  createMockGroupTableAccessPolicy,
  createMockTable,
} from "metabase-types/api/mocks";

import sandboxingReducer, { updatePolicy } from "../../actions";

import {
  FailedSandboxCellMark,
  FailedSandboxesNotice,
} from "./FailedSandboxes";

const SALES = createMockGroup({ id: 2, name: "Sales" });
const TABLE_COUNT = 7;
const TABLES = Array.from({ length: TABLE_COUNT }, (_, index) =>
  createMockTable({
    id: 10 + index,
    db_id: 1,
    schema: "PUBLIC",
    display_name: `Table ${index + 1}`,
  }),
);

const createFailedSandbox = (index: number) =>
  createMockGroupTableAccessPolicy({
    id: index + 1,
    group_id: SALES.id,
    table_id: TABLES[index].id,
    upgrade_failure: { reason: "missing-snippet" },
  });

const FAILED = createFailedSandbox(0);

const ATTRIBUTE_ONLY = createMockGroupTableAccessPolicy({
  id: 50,
  group_id: SALES.id,
  table_id: TABLES[1].id,
  attribute_remappings: { state: ["dimension", ["field", 1, null]] },
});

const FAILED_ENTITY: PermissionEntityId = {
  databaseId: 1,
  schemaName: "PUBLIC",
  tableId: FAILED.table_id,
};

const setupEndpoints = (sandboxes: GroupTableAccessPolicy[]) => {
  setupGroupTableAccessPoliciesEndpoint(sandboxes);
  setupGroupsEndpoint([SALES]);
  TABLES.forEach((table) => setupTableEndpoints(table));
};

interface CellSetupOpts {
  sandboxes: GroupTableAccessPolicy[];
  groupId?: GroupId;
  entityId?: PermissionEntityId;
  permission?: DataPermission;
  value?: DataPermissionValue;
  view?: "database" | "group";
}

const setupCell = ({
  sandboxes,
  groupId = SALES.id,
  entityId = FAILED_ENTITY,
  permission = DataPermission.VIEW_DATA,
  value = DataPermissionValue.SANDBOXED,
  view = "database",
}: CellSetupOpts) => {
  setupEndpoints(sandboxes);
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

const setupNotice = ({
  sandboxes,
}: {
  sandboxes: GroupTableAccessPolicy[];
}) => {
  setupEndpoints(sandboxes);
  return renderWithProviders(<FailedSandboxesNotice />);
};

const waitForSandboxes = () =>
  waitFor(() =>
    expect(fetchMock.callHistory.called("path:/api/mt/gtap")).toBe(true),
  );

type TestStore = ReturnType<typeof renderWithProviders>["store"];

const stageWrite = (store: TestStore, write: GroupTableAccessPolicyWrite) =>
  act(() => {
    store.dispatch(updatePolicy({ write, questions: [] }));
  });

const stageRepair = (
  store: TestStore,
  { id, group_id, table_id }: GroupTableAccessPolicy,
) => stageWrite(store, { id, group_id, table_id, query: null });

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
  it("should mark the cell of a sandbox that failed the upgrade, and explain the mark", async () => {
    setupCell({ sandboxes: [FAILED] });

    await userEvent.hover(await screen.findByText("Needs a query"));

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "The upgrade couldn’t copy the question this sandbox used. This group can’t query this table until you give the sandbox a query or a column filter. Click to repair it.",
    );
  });

  it("should link to the sandbox under the database view", async () => {
    setupCell({ sandboxes: [FAILED] });

    expect(
      await screen.findByRole("link", { name: /Needs a query/ }),
    ).toHaveAttribute(
      "href",
      "/admin/permissions/data/database/1/schema/PUBLIC/table/10/segmented/group/2",
    );
  });

  it("should link to the sandbox under the group view", async () => {
    setupCell({ sandboxes: [FAILED], view: "group" });

    expect(
      await screen.findByRole("link", { name: /Needs a query/ }),
    ).toHaveAttribute(
      "href",
      "/admin/permissions/data/group/2/database/1/schema/PUBLIC/10/segmented",
    );
  });

  it("should not mark an attribute-only sandbox", async () => {
    setupCell({
      sandboxes: [FAILED, ATTRIBUTE_ONLY],
      entityId: { ...FAILED_ENTITY, tableId: ATTRIBUTE_ONLY.table_id },
    });
    await waitForSandboxes();

    expect(screen.queryByText("Needs a query")).not.toBeInTheDocument();
  });

  it("should not mark the sandbox of another group on the table", async () => {
    setupCell({ sandboxes: [FAILED], groupId: 3 });
    await waitForSandboxes();

    expect(screen.queryByText("Needs a query")).not.toBeInTheDocument();
  });

  it("should mark only the View data column", async () => {
    setupCell({
      sandboxes: [FAILED],
      permission: DataPermission.CREATE_QUERIES,
    });
    await waitForSandboxes();

    expect(screen.queryByText("Needs a query")).not.toBeInTheDocument();
  });

  it("should not mark a cell that is changed from row and column security", async () => {
    setupCell({ sandboxes: [FAILED], value: DataPermissionValue.BLOCKED });
    await waitForSandboxes();

    expect(screen.queryByText("Needs a query")).not.toBeInTheDocument();
  });

  it("should drop the mark once a repair is staged, and mark again when the page's changes are discarded", async () => {
    const { store } = setupCell({ sandboxes: [FAILED] });
    expect(await screen.findByText("Needs a query")).toBeInTheDocument();

    stageRepair(store, FAILED);
    expect(screen.queryByText("Needs a query")).not.toBeInTheDocument();

    discardStagedChanges(store);
    expect(screen.getByText("Needs a query")).toBeInTheDocument();
  });

  it("should keep the mark when only remappings are staged", async () => {
    const { store } = setupCell({ sandboxes: [FAILED] });
    await screen.findByText("Needs a query");

    stageWrite(store, {
      id: FAILED.id,
      group_id: FAILED.group_id,
      table_id: FAILED.table_id,
      attribute_remappings: {},
    });

    expect(screen.getByText("Needs a query")).toBeInTheDocument();
  });
});

describe("FailedSandboxesNotice", () => {
  it("should be absent when no sandbox failed the upgrade", async () => {
    setupNotice({ sandboxes: [ATTRIBUTE_ONLY] });
    await waitForSandboxes();

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should name a single failed sandbox and link to it", async () => {
    setupNotice({ sandboxes: [FAILED, ATTRIBUTE_ONLY] });

    const notice = await screen.findByRole("alert");
    expect(notice).toHaveTextContent("1 sandbox needs a query");
    expect(notice).toHaveTextContent(
      "Sandboxes now keep their own copies of the questions they use. The upgrade couldn’t copy the question of 1 sandbox. Its group can’t query its table until you give the sandbox a query or a column filter.",
    );
    expect(
      await screen.findByRole("link", { name: "Sales on Table 1" }),
    ).toHaveAttribute(
      "href",
      "/admin/permissions/data/database/1/schema/PUBLIC/table/10/segmented/group/2",
    );
    expect(notice).not.toHaveTextContent(/more/);
  });

  it("should link to the first five failed sandboxes and count the rest", async () => {
    setupNotice({
      sandboxes: TABLES.map((_table, index) => createFailedSandbox(index)),
    });

    const notice = await screen.findByRole("alert");
    expect(notice).toHaveTextContent("7 sandboxes need a query");
    expect(notice).toHaveTextContent(
      "The upgrade couldn’t copy the questions of 7 sandboxes. Their groups can’t query their tables until you give each sandbox a query or a column filter.",
    );
    await waitFor(() =>
      expect(
        screen.getAllByRole("link").map((link) => link.textContent),
      ).toEqual([
        "Sales on Table 1",
        "Sales on Table 2",
        "Sales on Table 3",
        "Sales on Table 4",
        "Sales on Table 5",
      ]),
    );
    expect(notice).toHaveTextContent("and 2 more");
  });

  it("should leave out a sandbox whose repair is staged", async () => {
    const sandboxes = [createFailedSandbox(0), createFailedSandbox(1)];
    const { store } = setupNotice({ sandboxes });
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "2 sandboxes need a query",
    );

    stageRepair(store, sandboxes[0]);

    expect(screen.getByRole("alert")).toHaveTextContent(
      "1 sandbox needs a query",
    );
    expect(
      await screen.findByRole("link", { name: "Sales on Table 2" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: "Sales on Table 1" }),
    ).not.toBeInTheDocument();

    stageRepair(store, sandboxes[1]);

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should leave out a sandbox whose access is changed from row and column security, like its cell", async () => {
    const sandboxes = [createFailedSandbox(0), createFailedSandbox(1)];
    const { store } = setupNotice({ sandboxes });
    const database = createMockDatabase({ id: 1, tables: TABLES });
    const permission = {
      type: DataPermissionType.ACCESS,
      permission: DataPermission.VIEW_DATA,
    };
    const changeAccess = (value: DataPermissionValue) =>
      act(() => {
        store.dispatch({
          type: UPDATE_DATA_PERMISSION,
          payload: {
            groupId: SALES.id,
            permissionInfo: permission,
            value,
            entityId: FAILED_ENTITY,
            database,
          },
        });
      });
    act(() => {
      store.dispatch({
        type: LOAD_DATA_PERMISSIONS,
        payload: {
          groups: {
            [SALES.id]: {
              1: {
                [DataPermission.VIEW_DATA]: {
                  PUBLIC: Object.fromEntries(
                    sandboxes.map(({ table_id }) => [
                      table_id,
                      DataPermissionValue.SANDBOXED,
                    ]),
                  ),
                },
              },
            },
          },
          revision: 1,
        },
      });
    });
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "2 sandboxes need a query",
    );

    changeAccess(DataPermissionValue.BLOCKED);
    expect(screen.getByRole("alert")).toHaveTextContent(
      "1 sandbox needs a query",
    );

    changeAccess(DataPermissionValue.SANDBOXED);
    expect(screen.getByRole("alert")).toHaveTextContent(
      "2 sandboxes need a query",
    );
  });

  it("should go once the permissions are saved with the sandbox repaired", async () => {
    const { store } = setupNotice({ sandboxes: [FAILED] });
    expect(await screen.findByRole("alert")).toBeInTheDocument();

    fetchMock.removeRoutes();
    setupEndpoints([{ ...FAILED, upgrade_failure: null }]);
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
