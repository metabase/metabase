import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryMetadataEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupGroupsEndpoint,
  setupRecentViewsAndSelectionsEndpoints,
  setupTokenStatusEndpoint,
  setupUserAttributesEndpoint,
  setupValidateSandboxEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  type TestRouter,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { getRoutes } from "metabase/admin/permissions/routes";
import { Route } from "metabase/router";
import { checkNotNull } from "metabase/utils/types";
import type {
  Database,
  DatabaseId,
  GroupId,
  GroupInfo,
  GroupTableAccessPolicy,
  Impersonation,
  TokenFeatures,
  UpdatePermissionsGraphRequest,
} from "metabase-types/api";
import { DataPermission, DataPermissionValue as V } from "metabase-types/api";
import {
  COMMON_DATABASE_FEATURES,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockDatabase,
  createMockTable,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import { createMockGroup } from "metabase-types/api/mocks/group";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

// The groups and default values of the e2e default snapshot, so that the rows
// match the e2e tables these tests replaced.
export const ADMIN_GROUP = createMockGroup({
  id: 2,
  name: "Administrators",
  magic_group_type: "admin",
});
export const ALL_USERS_GROUP = createMockGroup({
  id: 1,
  name: "All Users",
  magic_group_type: "all-internal-users",
});
export const DATA_ANALYSTS_GROUP = createMockGroup({
  id: 3,
  name: "Data Analysts",
  magic_group_type: "data-analyst",
});
export const COLLECTION_GROUP = createMockGroup({
  id: 4,
  name: "collection",
  magic_group_type: null,
});
export const DATA_GROUP = createMockGroup({
  id: 5,
  name: "data",
  magic_group_type: null,
});
export const NOSQL_GROUP = createMockGroup({
  id: 6,
  name: "nosql",
  magic_group_type: null,
});
export const READONLY_GROUP = createMockGroup({
  id: 7,
  name: "readonly",
  magic_group_type: null,
});

export const OSS_GROUPS = [
  ADMIN_GROUP,
  ALL_USERS_GROUP,
  COLLECTION_GROUP,
  DATA_GROUP,
  NOSQL_GROUP,
  READONLY_GROUP,
];

export const EE_GROUPS = [
  ADMIN_GROUP,
  ALL_USERS_GROUP,
  DATA_ANALYSTS_GROUP,
  COLLECTION_GROUP,
  DATA_GROUP,
  NOSQL_GROUP,
  READONLY_GROUP,
];

// The e2e sample database has eight tables. Orders is the fifth, so a test
// that targets it fails if the code always picks the first table.
const EXTRA_TABLE_NAMES = [
  "Accounts",
  "Analytic Events",
  "Feedback",
  "Invoices",
];

export const SAMPLE_TABLE_NAMES = [
  "Accounts",
  "Analytic Events",
  "Feedback",
  "Invoices",
  "Orders",
  "People",
  "Products",
  "Reviews",
];

export const SAMPLE_DATABASE = (() => {
  const database = createSampleDatabase();
  return {
    ...database,
    tables: [
      ...(database.tables ?? []),
      ...EXTRA_TABLE_NAMES.map((displayName, index) =>
        createMockTable({
          id: 100 + index,
          db_id: database.id,
          schema: "PUBLIC",
          name: displayName.toUpperCase().replace(" ", "_"),
          display_name: displayName,
        }),
      ),
    ],
  };
})();

export const POSTGRES_DATABASE_ID = 2;

export const POSTGRES_DATABASE = createMockDatabase({
  id: POSTGRES_DATABASE_ID,
  name: "QA Postgres12",
  engine: "postgres",
  details: { user: "metabase" },
  features: [...COMMON_DATABASE_FEATURES, "connection-impersonation"],
  tables: SAMPLE_TABLE_NAMES.map((displayName, index) =>
    createMockTable({
      id: 200 + index,
      db_id: POSTGRES_DATABASE_ID,
      schema: "public",
      name: displayName.toLowerCase().replace(" ", "_"),
      display_name: displayName,
    }),
  ),
});

/**
 * The permissions of a database as the server mock holds them: plain JSON
 * that it reshapes the way the backend does, and only sends over the wire.
 */
type PermissionNode = string | { [key: string]: PermissionNode };
type PermissionMap = { [key: string]: PermissionNode };

function isPermissionNode(value: unknown): value is PermissionNode {
  if (typeof value === "string") {
    return true;
  }
  return (
    typeof value === "object" &&
    value != null &&
    !Array.isArray(value) &&
    Object.values(value).every(isPermissionNode)
  );
}

function toPermissionMap(value: unknown): PermissionMap {
  if (!isPermissionNode(value) || typeof value === "string") {
    throw new Error(`Not a permissions object: ${JSON.stringify(value)}`);
  }
  return value;
}

/** A permissions graph as the server mock holds it. */
export type ServerGraph = Record<string, Record<string, PermissionMap>>;

const db = (
  view: string,
  create: string,
  download: string,
  extra: PermissionMap = {},
): PermissionMap => ({
  [DataPermission.VIEW_DATA]: view,
  [DataPermission.CREATE_QUERIES]: create,
  [DataPermission.DOWNLOAD]: { schemas: download },
  ...extra,
});

/**
 * The permissions of the e2e default snapshot, for each database. The backend
 * sends `data-model: "all"`, which `DataModelPermissions` does not type, so
 * the graph is plain JSON.
 */
export function createDefaultGraph(
  databases: Database[],
  groups: GroupInfo[],
): ServerGraph {
  const byGroup: Record<GroupId, PermissionMap> = {
    [ADMIN_GROUP.id]: db(V.UNRESTRICTED, V.QUERY_BUILDER_AND_NATIVE, V.FULL, {
      [DataPermission.DATA_MODEL]: { schemas: V.ALL },
      [DataPermission.DETAILS]: V.YES,
    }),
    [ALL_USERS_GROUP.id]: db(V.UNRESTRICTED, V.NO, V.FULL),
    [DATA_ANALYSTS_GROUP.id]: db(V.BLOCKED, V.NO, V.NONE, {
      [DataPermission.DATA_MODEL]: { schemas: V.ALL },
    }),
    [COLLECTION_GROUP.id]: db(V.UNRESTRICTED, V.NO, V.FULL),
    [DATA_GROUP.id]: db(V.UNRESTRICTED, V.QUERY_BUILDER_AND_NATIVE, V.FULL),
    [NOSQL_GROUP.id]: db(V.UNRESTRICTED, V.QUERY_BUILDER, V.FULL),
    [READONLY_GROUP.id]: db(V.UNRESTRICTED, V.NO, V.FULL),
  };

  return Object.fromEntries(
    groups.map((group) => [
      group.id,
      Object.fromEntries(
        databases.map((database) => [database.id, byGroup[group.id]]),
      ),
    ]),
  );
}

/** Collapses a schema or table map whose entries all hold the same value. */
function collapse(value: PermissionNode): PermissionNode {
  if (typeof value === "string") {
    return value;
  }
  const entries = Object.entries(value).map(
    ([key, child]): [string, PermissionNode] => [key, collapse(child)],
  );
  const [first] = entries;
  const isUniform =
    first != null &&
    typeof first[1] === "string" &&
    entries.every(([, child]) => child === first[1]);
  return isUniform ? first[1] : Object.fromEntries(entries);
}

/** Spreads a schema or database value over the schemas and tables of `shape`. */
function expand(value: PermissionNode, shape: PermissionMap): PermissionMap {
  if (typeof value !== "string") {
    return structuredClone(value);
  }
  return Object.fromEntries(
    Object.entries(shape).map(([schema, tables]) => [
      schema,
      typeof tables === "string"
        ? value
        : Object.fromEntries(
            Object.keys(tables).map((table) => [table, value]),
          ),
    ]),
  );
}

/**
 * Like the backend, which sets create queries and download to "no" for a
 * blocked database or table (data_permissions_test.clj, "Setting view-data to
 * :blocked for tables also sets create-queries and download-results to :no").
 */
function applyBlockedImplications(permissions: PermissionMap): PermissionMap {
  const viewData = permissions[DataPermission.VIEW_DATA];
  if (viewData === V.BLOCKED) {
    return {
      ...permissions,
      [DataPermission.CREATE_QUERIES]: V.NO,
      [DataPermission.DOWNLOAD]: { schemas: V.NONE },
    };
  }
  if (viewData == null || typeof viewData === "string") {
    return permissions;
  }
  const blockedPaths = Object.entries(viewData).flatMap(
    ([schema, tables]): [string, string?][] => {
      if (typeof tables === "string") {
        return tables === V.BLOCKED ? [[schema]] : [];
      }
      return Object.entries(tables)
        .filter(([, value]) => value === V.BLOCKED)
        .map(([table]) => [schema, table]);
    },
  );
  if (blockedPaths.length === 0) {
    return permissions;
  }

  const setBlocked = (value: PermissionNode, blockedValue: string) => {
    const tree = expand(value, viewData);
    blockedPaths.forEach(([schema, table]) => {
      const schemaTree = tree[schema];
      if (table == null || typeof schemaTree !== "object") {
        tree[schema] = blockedValue;
      } else {
        schemaTree[table] = blockedValue;
      }
    });
    return tree;
  };

  const createQueries = permissions[DataPermission.CREATE_QUERIES];
  const download = permissions[DataPermission.DOWNLOAD];
  const downloadSchemas =
    typeof download === "object" ? download.schemas : undefined;
  return {
    ...permissions,
    ...(createQueries != null
      ? { [DataPermission.CREATE_QUERIES]: setBlocked(createQueries, V.NO) }
      : {}),
    ...(typeof download === "object" && downloadSchemas != null
      ? {
          [DataPermission.DOWNLOAD]: {
            ...download,
            schemas: setBlocked(downloadSchemas, V.NONE),
          },
        }
      : {}),
  };
}

/**
 * Like the backend, which returns one value for a schema or database whose
 * tables all have the same value (`perms-are-renamed-test` in
 * permissions_rest/data_permissions/graph_test.clj).
 */
function collapsePermissions(permissions: PermissionMap): PermissionMap {
  return Object.fromEntries(
    Object.entries(permissions).map(([key, value]) => {
      if (typeof value === "object" && value.schemas != null) {
        return [key, { ...value, schemas: collapse(value.schemas) }];
      }
      return [key, collapse(value)];
    }),
  );
}

type SavePermissionsRequest = UpdatePermissionsGraphRequest & {
  sandboxes?: GroupTableAccessPolicy[];
  impersonations?: Impersonation[];
};

function parseSaveRequest(body: unknown): SavePermissionsRequest {
  // The body is the request the app built from its own typed save payload
  // (saveDataPermissions and the plugins' permissionsPayloadExtraSelectors),
  // serialized by the API client, so it parses back to that type.
  return JSON.parse(String(body)) as SavePermissionsRequest;
}

interface GraphServerState {
  revision: number;
  graph: ServerGraph;
  sandboxes: GroupTableAccessPolicy[];
  impersonations: Impersonation[];
}

interface GraphServerOpts {
  databases: Database[];
  groups: GroupInfo[];
  graph?: ServerGraph;
}

/**
 * A permissions graph backend: the GET endpoints read the stored graph, and
 * the PUT endpoint refuses a stale revision with a 409, like the backend does,
 * then stores the groups it was sent and returns them with a new revision.
 */
export function setupPermissionsGraphServer({
  databases,
  groups,
  graph = createDefaultGraph(databases, groups),
}: GraphServerOpts) {
  const state: GraphServerState = {
    revision: 1,
    graph: Object.fromEntries(
      Object.entries(graph).map(([groupId, groupGraph]) => [
        groupId,
        Object.fromEntries(
          Object.entries(groupGraph).map(([databaseId, permissions]) => [
            databaseId,
            toPermissionMap(permissions),
          ]),
        ),
      ]),
    ),
    sandboxes: [],
    impersonations: [],
  };

  const graphFor = (
    groupIds: (GroupId | string)[],
    databaseIds?: DatabaseId[],
  ) => ({
    revision: state.revision,
    groups: Object.fromEntries(
      groupIds.map((groupId) => {
        const groupGraph = state.graph[groupId] ?? {};
        return [
          groupId,
          databaseIds == null
            ? groupGraph
            : Object.fromEntries(
                databaseIds
                  .filter((id) => groupGraph[id] != null)
                  .map((id) => [id, groupGraph[id]]),
              ),
        ];
      }),
    ),
  });

  fetchMock.get("path:/api/permissions/graph", () =>
    graphFor(groups.map((group) => group.id)),
  );
  groups.forEach((group) => {
    fetchMock.get(`path:/api/permissions/graph/group/${group.id}`, () =>
      graphFor([group.id]),
    );
  });
  databases.forEach((database) => {
    fetchMock.get(`path:/api/permissions/graph/db/${database.id}`, () =>
      graphFor(
        groups.map((group) => group.id),
        [database.id],
      ),
    );
  });

  fetchMock.put("path:/api/permissions/graph", (call) => {
    const body = parseSaveRequest(call.options.body);
    if (body.revision !== state.revision) {
      return { status: 409, body: { message: "Conflict" } };
    }
    Object.entries(body.groups).forEach(([groupId, groupGraph]) => {
      const collapsed = Object.fromEntries(
        Object.entries(groupGraph).map(([databaseId, permissions]) => [
          databaseId,
          collapsePermissions(
            applyBlockedImplications(toPermissionMap(permissions)),
          ),
        ]),
      );
      state.graph[groupId] = { ...state.graph[groupId], ...collapsed };
    });
    state.revision += 1;
    const sandboxes = body.sandboxes ?? [];
    const impersonations = body.impersonations ?? [];
    state.sandboxes = [
      ...state.sandboxes.filter(
        (old) =>
          !sandboxes.some(
            (sandbox) =>
              sandbox.group_id === old.group_id &&
              sandbox.table_id === old.table_id,
          ),
      ),
      ...sandboxes,
    ];
    state.impersonations = [
      ...state.impersonations.filter(
        (old) =>
          !impersonations.some(
            (impersonation) =>
              impersonation.group_id === old.group_id &&
              impersonation.db_id === old.db_id,
          ),
      ),
      ...impersonations,
    ];
    return {
      ...graphFor(Object.keys(body.groups)),
      ...(body.sandboxes ? { sandboxes: body.sandboxes } : {}),
      ...(body.impersonations ? { impersonations: body.impersonations } : {}),
    };
  });

  // a handler that returns null tells fetch-mock it has no response
  const jsonResponse = (body: unknown) => ({
    status: 200,
    body: JSON.stringify(body),
    headers: { "Content-Type": "application/json" },
  });

  const searchParam = (url: string, name: string) =>
    Number(new URL(url, "http://localhost").searchParams.get(name));

  fetchMock.get("path:/api/mt/gtap", (call) => {
    const groupId = searchParam(call.url, "group_id");
    const tableId = searchParam(call.url, "table_id");
    if (groupId === 0 || tableId === 0) {
      return jsonResponse(state.sandboxes);
    }
    return jsonResponse(
      state.sandboxes.find(
        (sandbox) =>
          sandbox.group_id === groupId && sandbox.table_id === tableId,
      ) ?? null,
    );
  });

  fetchMock.get("path:/api/ee/advanced-permissions/impersonation", (call) => {
    const groupId = searchParam(call.url, "group_id");
    const databaseId = searchParam(call.url, "db_id");
    return jsonResponse(
      state.impersonations.find(
        (impersonation) =>
          impersonation.group_id === groupId &&
          impersonation.db_id === databaseId,
      ) ?? null,
    );
  });

  return {
    getGraph: () => state.graph,
    getSandboxes: () => state.sandboxes,
    getImpersonations: () => state.impersonations,
    getRevision: () => state.revision,
    lastPutBody: () => {
      const call = fetchMock.callHistory.lastCall(
        "path:/api/permissions/graph",
        { method: "PUT" },
      );
      return call ? parseSaveRequest(call.options.body) : undefined;
    },
    putCount: () =>
      fetchMock.callHistory.calls("path:/api/permissions/graph", {
        method: "PUT",
      }).length,
  };
}

export const USER_ATTRIBUTES = ["role", "attr_uid"];

/** What the row and column security modal loads besides the policy. */
function setupSandboxingModalEndpoints(
  databases: Database[],
  groups: GroupInfo[],
) {
  const rootCollection = createMockCollection({
    id: "root",
    name: "Our analytics",
    can_write: true,
  });
  setupCollectionsEndpoints({
    collections: [rootCollection],
    rootCollection,
  });
  setupRecentViewsAndSelectionsEndpoints([]);
  setupAdhocQueryMetadataEndpoint(createMockCardQueryMetadata({ databases }));
  setupValidateSandboxEndpoint();
  groups.forEach((group) => {
    fetchMock.get(`path:/api/permissions/group/${group.id}`, {
      ...group,
      members: [],
    });
  });
}

let currentRouter: TestRouter | undefined;

/** The path and hash the editor is at, to check where it navigates. */
export function getLocation() {
  const location = currentRouter?.location;
  return location ? `${location.pathname}${location.hash}` : "";
}

export const PRO_SELF_HOSTED_FEATURES: Partial<TokenFeatures> = {
  advanced_permissions: true,
  sandboxes: true,
  "transforms-basic": true,
};

interface RenderOpts extends GraphServerOpts {
  initialRoute: string;
  tokenFeatures?: Partial<TokenFeatures>;
}

/**
 * Renders the permissions route tree of the app (`getRoutes` in
 * permissions/routes.tsx), so the plugin routes such as the sandboxing and
 * impersonation modals are wired up the way the app wires them.
 */
export async function renderDataPermissions({
  databases,
  groups,
  graph,
  initialRoute,
  tokenFeatures = {},
}: RenderOpts) {
  setupDatabasesEndpoints(databases);
  setupGroupsEndpoint(groups);
  setupTokenStatusEndpoint({ valid: true });
  setupUserAttributesEndpoint(USER_ATTRIBUTES);
  setupSandboxingModalEndpoints(databases, groups);
  databases.forEach((database) => {
    fetchMock.get(`path:/api/database/${database.id}/metadata`, database);
  });
  const server = setupPermissionsGraphServer({ databases, groups, graph });

  const { router } = renderWithProviders(
    <>
      <Route path="/admin/permissions">{getRoutes()}</Route>
      <Route path="/admin/databases/:databaseId/edit" element={<div />} />
    </>,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: createMockState({
        settings: mockSettings({
          "token-features": createMockTokenFeatures(tokenFeatures),
          "transforms-enabled": true,
          "show-updated-permission-modal": false,
        }),
      }),
    },
  );

  currentRouter = router;

  // the pages are lazy routes, so the loader shows only once they are loaded
  await screen.findByRole("tab", { name: "Data" });
  await waitForLoaderToBeRemoved();

  return { server };
}

// Column indexes, as in the e2e tests.
export const VIEW_DATA = 0;
export const CREATE_QUERIES = 1;
export const DOWNLOAD = 2;

export function getPermissionTable() {
  return screen.getByTestId("permission-table");
}

export function getRow(item: string) {
  const rows = within(getPermissionTable()).getAllByRole("row");
  const row = rows.find(
    (row) =>
      row.querySelector("td") != null &&
      within(row).queryAllByText(item, { exact: true }).length > 0,
  );
  if (!row) {
    throw new Error(`No permission row for ${item}`);
  }
  return row;
}

export function getPermissionCells(item: string) {
  return within(getRow(item)).getAllByTestId("permissions-select");
}

export function getPermissionCell(item: string, index: number) {
  return getPermissionCells(item)[index];
}

/** The rows of the table, each as its name and the text of its cells. */
export function getPermissionTableRows() {
  return within(getPermissionTable())
    .getAllByRole("row")
    .filter((row) => row.querySelector("td") != null)
    .map((row) => {
      const cells = within(row).getAllByTestId("permissions-select");
      const name = row.querySelector("td")?.textContent?.trim();
      return [name, ...cells.map((cell) => cell.textContent?.trim())];
    });
}

/** Like H.assertPermissionTable: the table has these rows, in this order. */
export async function expectPermissionTable(rows: string[][]) {
  await screen.findByTestId("permission-table");
  expect(getPermissionTableRows()).toEqual(rows);
}

/** Opens a permission select, and returns its popover: options and actions. */
export async function openPermissionSelect(item: string, index: number) {
  await userEvent.click(getPermissionCell(item, index));
  const options = await screen.findByRole("listbox");
  return checkNotNull(options.parentElement);
}

export async function modifyPermission(
  item: string,
  index: number,
  value: string,
) {
  const list = await openPermissionSelect(item, index);
  await userEvent.click(within(list).getByText(value));
}

export function expectCellDisabled(
  item: string,
  index: number,
  disabled: boolean,
) {
  expect(getPermissionCell(item, index)).toHaveAttribute(
    "aria-disabled",
    String(disabled),
  );
}

export async function selectSidebarItem(name: string) {
  await userEvent.click(
    await screen.findByRole("menuitem", { name: new RegExp(name) }),
  );
  await screen.findByTestId("permission-table");
}

export async function savePermissions({ message }: { message?: string } = {}) {
  await userEvent.click(screen.getByRole("button", { name: "Save changes" }));
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByText("Save permissions?")).toBeInTheDocument();
  if (message) {
    // like cy.contains, the message may span several elements
    expect(dialog).toHaveTextContent(message);
  }
  await userEvent.click(within(dialog).getByRole("button", { name: "Yes" }));
  await waitForSaved();
}

async function waitForSaved() {
  await waitFor(() =>
    expect(
      screen.queryByRole("button", { name: "Save changes" }),
    ).not.toBeInTheDocument(),
  );
}
