import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { getStore } from "__support__/entities-store";
import {
  setupBookmarksEndpoints,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupCurrentUserEndpoint,
  setupDatabaseEndpoints,
  setupDatabaseListEndpoint,
  setupDatabaseUsageInfoEndpoint,
  setupEnginesEndpoint,
  setupSdkReactVersionNoticeEndpoints,
  setupSettingEndpoint,
  setupUserAttributesEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  createMockAdminAppState,
  createMockAdminState,
  createMockState,
} from "__support__/state";
import { renderRoutes, screen, waitFor, within } from "__support__/ui";
import { appReducer } from "metabase/admin/app/reducers";
import { getRoutes } from "metabase/admin/routes";
import { Api } from "metabase/api/api";
import { Unauthorized } from "metabase/common/components/ErrorPages";
import { currentUserApi } from "metabase/current-user";
import { reinitialize } from "metabase/plugins";
import { combineReducers } from "metabase/redux";
import { CanAccessSettings, IsAdmin } from "metabase/route-guards";
import { Outlet, Route, toRouteObjects } from "metabase/router";
import type { User, UserPermissions } from "metabase-types/api";
import {
  createMockDatabase,
  createMockEngines,
  createMockTokenFeatures,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

import { Navbar } from "./Navbar";

const OTHER_DATABASE = createMockDatabase({ id: 2, name: "Analytics" });
const SAMPLE_DATABASE = createMockDatabase({
  id: 1,
  name: "Sample Database",
  is_sample: true,
});

/**
 * The admin tabs a user gets, worked out the way the app does it: the paths
 * reducer and the plugin path getters react to the current user request.
 */
async function getAdminPathsForUser(user: User) {
  setupCurrentUserEndpoint(user);
  const store = getStore(
    {
      [Api.reducerPath]: Api.reducer,
      admin: combineReducers({ app: appReducer }),
    },
    {},
    [Api.middleware],
  );
  await store.dispatch(currentUserApi.endpoints.getCurrentUser.initiate());
  const paths = store.getState().admin.app.paths;
  store.dispatch(Api.util.resetApiState());
  return paths;
}

function Layout() {
  return (
    <>
      <Navbar />
      <Outlet />
    </>
  );
}

async function setup({
  permissions,
  initialRoute,
}: {
  permissions: Partial<UserPermissions>;
  initialRoute: string;
}) {
  const tokenFeatures = createMockTokenFeatures({
    advanced_permissions: true,
  });
  const settings = mockSettings({
    "has-user-setup": true,
    "token-features": tokenFeatures,
  });
  // The plugins read the token features when they initialize.
  setupEnterprisePlugins();

  const user = createMockUser({
    is_superuser: false,
    permissions: createMockUserPermissions(permissions),
  });
  const paths = await getAdminPathsForUser(user);

  // `/admin` itself is outside the admin app, so the main navbar shows
  // until the redirect lands.
  setupBookmarksEndpoints([]);
  setupCollectionsEndpoints({ collections: [] });
  setupCollectionItemsEndpoint({
    collection: { id: "root" },
    collectionItems: [],
  });
  setupSettingEndpoint({ settingKey: "version-info", settingValue: {} });
  setupEnginesEndpoint(createMockEngines());
  setupSdkReactVersionNoticeEndpoints();
  setupDatabaseListEndpoint([OTHER_DATABASE, SAMPLE_DATABASE]);
  setupDatabaseEndpoints(SAMPLE_DATABASE);
  setupDatabaseUsageInfoEndpoint(SAMPLE_DATABASE, {
    question: 0,
    dataset: 0,
    metric: 0,
    segment: 0,
    transform: 0,
  });
  setupUserAttributesEndpoint([]);
  fetchMock.get(`path:/api/database/${SAMPLE_DATABASE.id}/settings-available`, {
    settings: {},
  });

  const { router } = renderRoutes(
    (store) =>
      toRouteObjects(
        <>
          <Route element={<Layout />}>
            {getRoutes(store, CanAccessSettings, IsAdmin)}
          </Route>
          <Route path="/unauthorized" element={<Unauthorized />} />
        </>,
      ),
    {
      initialRoute,
      storeInitialState: createMockState({
        currentUser: user,
        admin: createMockAdminState({
          app: createMockAdminAppState({ paths }),
        }),
        settings,
      }),
    },
  );

  return { getPathname: () => router?.location.pathname };
}

function getAdminTabs() {
  return within(screen.getByTestId("admin-navbar-items"));
}

describe("admin routes for a database manager (enterprise)", () => {
  afterEach(() => {
    reinitialize();
  });

  it("sends a database manager from /admin to the databases page, and opens a database from there (metabase#22293)", async () => {
    const { getPathname } = await setup({
      permissions: { can_access_db_details: true },
      initialRoute: "/admin",
    });

    await waitFor(() => expect(getPathname()).toBe("/admin/databases"));
    await userEvent.click(
      await screen.findByRole("link", { name: /Sample Database/ }),
    );
    expect(getPathname()).toBe(`/admin/databases/${SAMPLE_DATABASE.id}`);
    expect(
      await screen.findByTestId("database-connection-info-section"),
    ).toBeInTheDocument();
  });

  it("shows a database manager only the Databases tab (metabase#22293)", async () => {
    await setup({
      permissions: { can_access_db_details: true },
      initialRoute: "/admin/databases",
    });

    await screen.findByTestId("admin-navbar-items");
    expect(
      getAdminTabs().getByRole("link", { name: "Databases" }),
    ).toBeInTheDocument();
    expect(
      getAdminTabs().queryByRole("link", { name: "Settings" }),
    ).not.toBeInTheDocument();
    expect(
      getAdminTabs().queryByRole("link", { name: "Table Metadata" }),
    ).not.toBeInTheDocument();
  });

  it("shows the Settings and Table Metadata tabs to a user who also has those permissions", async () => {
    await setup({
      permissions: {
        can_access_db_details: true,
        can_access_data_model: true,
        can_access_setting: true,
      },
      initialRoute: "/admin/databases",
    });

    await screen.findByTestId("admin-navbar-items");
    for (const name of ["Settings", "Databases", "Table Metadata"]) {
      expect(getAdminTabs().getByRole("link", { name })).toBeInTheDocument();
    }
  });

  it("does not let a database manager add a database (metabase-private#236)", async () => {
    const { getPathname } = await setup({
      permissions: { can_access_db_details: true },
      initialRoute: "/admin/databases/create",
    });

    await waitFor(() => expect(getPathname()).toBe("/unauthorized"));
    const statuses = await screen.findAllByRole("status");
    expect(statuses.map((status) => status.textContent)).toContain(
      "Sorry, you don’t have permission to see that.",
    );
    expect(screen.getByRole("img", { name: /key/ })).toBeInTheDocument();
  });
});
