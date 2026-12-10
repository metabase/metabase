import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupCollectionPermissionsGraphEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupGroupTableAccessPoliciesEndpoint,
  setupGroupsEndpoint,
  setupStatefulSettingsEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen, within } from "__support__/ui";
import { getRoutes } from "metabase/admin/permissions/routes";
import { Outlet, Route } from "metabase/router";
import { useGetSettingsQuery } from "metabase/settings";
import type {
  DatabasePermissions,
  EnterpriseSettings,
  GroupId,
  TokenFeatures,
} from "metabase-types/api";
import { DataPermissionValue } from "metabase-types/api";
import {
  createMockCollection,
  createMockGroup,
  createMockPermissionsGraph,
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

export const SAMPLE_DATABASE = createSampleDatabase();

export const ALL_USERS_GROUP = createMockGroup({
  id: 1,
  name: "All Users",
  magic_group_type: "all-internal-users",
});
export const ADMIN_GROUP = createMockGroup({
  id: 2,
  name: "Administrators",
  magic_group_type: "admin",
});
export const COLLECTION_GROUP = createMockGroup({ id: 3, name: "collection" });
export const DATA_GROUP = createMockGroup({ id: 4, name: "data" });
const GROUPS = [ALL_USERS_GROUP, ADMIN_GROUP, COLLECTION_GROUP, DATA_GROUP];

type PermissionsByGroupId = Partial<
  Record<GroupId, Partial<DatabasePermissions>>
>;

const NO_QUERIES: Partial<DatabasePermissions> = {
  "create-queries": DataPermissionValue.NO,
};
const PERMISSIONS_BY_GROUP_ID: PermissionsByGroupId = {
  [ALL_USERS_GROUP.id]: NO_QUERIES,
  [COLLECTION_GROUP.id]: NO_QUERIES,
};

const FIRST_COLLECTION_ID = 10;

const CHILD_COLLECTION_ID = 11;

export const FIRST_COLLECTION = createMockCollection({
  id: FIRST_COLLECTION_ID,
  name: "First collection",
  children: [
    createMockCollection({
      id: CHILD_COLLECTION_ID,
      name: "Child collection",
      location: `/${FIRST_COLLECTION_ID}/`,
      children: [],
    }),
  ],
});

export const SPLIT_PERMISSIONS_MESSAGE =
  /Your data permissions may look different, but the access hasn’t changed/;

/**
 * The permissions graph endpoints, with the revision the backend reports at
 * the time of each request.
 */
function setupDataPermissionsEndpoints(
  permissionsByGroupId: PermissionsByGroupId,
) {
  const state = { revision: 1 };
  const graph = (groups = GROUPS, databases = [SAMPLE_DATABASE]) => ({
    ...createMockPermissionsGraph({
      groups,
      databases,
      permissionsByGroupId,
    }),
    revision: state.revision,
  });

  fetchMock.get("path:/api/permissions/graph", () => graph());
  GROUPS.forEach((group) => {
    fetchMock.get(`path:/api/permissions/graph/group/${group.id}`, () =>
      graph([group]),
    );
  });
  fetchMock.get(`path:/api/permissions/graph/db/${SAMPLE_DATABASE.id}`, () =>
    graph(),
  );
  return state;
}

/**
 * The app keeps the session properties subscribed (`AppComponent`), so a
 * pessimistic setting write refetches them
 */
function SessionPropertiesSubscriber() {
  useGetSettingsQuery();
  return <Outlet />;
}

interface SetupOpts {
  initialRoute: string;
  settings?: Partial<EnterpriseSettings>;
  /** Data permissions over the defaults of each group */
  permissionsByGroupId?: PermissionsByGroupId;
  /** Initializes the enterprise plugins with these token features */
  tokenFeatures?: Partial<TokenFeatures>;
}

export function setup({
  initialRoute,
  settings = {},
  permissionsByGroupId = {},
  tokenFeatures,
}: SetupOpts) {
  setupDatabasesEndpoints([SAMPLE_DATABASE]);
  setupGroupsEndpoint(GROUPS);
  setupGroupTableAccessPoliciesEndpoint([]);
  fetchMock.get(
    `path:/api/database/${SAMPLE_DATABASE.id}/metadata`,
    SAMPLE_DATABASE,
  );
  const revisionState = setupDataPermissionsEndpoints({
    ...PERMISSIONS_BY_GROUP_ID,
    ...permissionsByGroupId,
  });
  setupCollectionsEndpoints({
    collections: [FIRST_COLLECTION],
    rootCollection: createMockCollection({
      id: "root",
      name: "Our analytics",
      children: [FIRST_COLLECTION],
    }),
  });
  setupCollectionPermissionsGraphEndpoint({
    revision: 1,
    groups: {
      [ALL_USERS_GROUP.id]: {
        root: "none",
        [FIRST_COLLECTION_ID]: "none",
        [CHILD_COLLECTION_ID]: "none",
      },
      [ADMIN_GROUP.id]: {
        root: "write",
        [FIRST_COLLECTION_ID]: "write",
        [CHILD_COLLECTION_ID]: "write",
      },
      [COLLECTION_GROUP.id]: {
        root: "write",
        [FIRST_COLLECTION_ID]: "write",
        [CHILD_COLLECTION_ID]: "write",
      },
      [DATA_GROUP.id]: {
        root: "none",
        [FIRST_COLLECTION_ID]: "none",
        [CHILD_COLLECTION_ID]: "none",
      },
    },
  });

  const allSettings = createMockSettings({
    "show-updated-permission-modal": false,
    "show-updated-permission-banner": false,
    "token-features": createMockTokenFeatures(tokenFeatures),
    ...settings,
  });
  const settingsStore = setupStatefulSettingsEndpoints(allSettings);
  const storeSettings = mockSettings(allSettings);
  if (tokenFeatures) {
    fetchMock.get("path:/api/ee/advanced-permissions/application/graph", {
      revision: 1,
      groups: {},
    });
    setupEnterprisePlugins();
  }

  // The app's own route tree, so the tabs, redirects and leave guards are the
  // ones the app mounts
  const { router, unmount, store } = renderWithProviders(
    <Route path="/" element={<SessionPropertiesSubscriber />}>
      <Route path="admin/permissions">{getRoutes()}</Route>
    </Route>,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: { settings: storeSettings },
    },
  );

  return { router, unmount, store, revisionState, settingsStore };
}

export const getPermissionsSelect = (rowName: string, index = 0) =>
  within(screen.getByRole("row", { name: new RegExp(rowName) })).getAllByTestId(
    "permissions-select",
  )[index];

export async function modifyPermission(rowName: string, value: string) {
  await userEvent.click(getPermissionsSelect(rowName));
  const listbox = await screen.findByRole("listbox");
  await userEvent.click(within(listbox).getByText(value));
}

export async function selectSidebarItem(name: string) {
  await userEvent.click(await screen.findByRole("menuitem", { name }));
}

export async function openGroup(name: string) {
  await selectSidebarItem(name);
  expect(
    await screen.findByText(`Permissions for the ${name} group`),
  ).toBeInTheDocument();
}

export async function confirmSave() {
  await userEvent.click(screen.getByRole("button", { name: "Save changes" }));
  const modal = await screen.findByRole("dialog", {
    name: "Save permissions?",
  });
  await userEvent.click(within(modal).getByRole("button", { name: "Yes" }));
}

export function getLastRequestBody(url: string): unknown {
  return JSON.parse(
    String(
      fetchMock.callHistory.lastCall(url, { method: "PUT" })?.options?.body,
    ),
  );
}
