import { render as testingLibraryRender } from "@testing-library/react";
import fetchMock from "fetch-mock";

import {
  setupEnterpriseOnlyPlugin,
  setupEnterprisePlugins,
} from "__support__/enterprise";
import {
  setupApiKeyEndpoints,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupEmailEndpoints,
  setupEnginesEndpoint,
  setupGroupsEndpoint,
  setupLibraryEndpoints,
  setupNotificationChannelsEndpoints,
  setupPropertiesEndpoints,
  setupRemoteSyncDirtyEndpoint,
  setupRemoteSyncHasSyncedContentEndpoint,
  setupRemoteSyncIsDirtyEndpoint,
  setupRemoteSyncWorktreesEndpoint,
  setupSdkReactVersionNoticeEndpoints,
  setupSettingEndpoint,
  setupSettingsEndpoints,
  setupSlackAppInfoEndpoint,
  setupSlackManifestEndpoint,
  setupTimezonesEndpoint,
  setupTokenStatusEndpoint,
  setupUploadManagementEndpoint,
  setupUserKeyValueEndpoints,
} from "__support__/server-mocks";
import { setupWebhookChannelsEndpoint } from "__support__/server-mocks/channel";
import { mockSettings } from "__support__/settings";
import {
  createMockAdminAppState,
  createMockAdminState,
  createMockState,
} from "__support__/state";
import { getTestStoreAndWrapper, screen } from "__support__/ui";
import { getAdminPaths } from "metabase/admin/app/reducers";
import { getRoutes as getAdminRoutes } from "metabase/admin/routes";
import { getSettingsRoutes } from "metabase/admin/settingsRoutes";
import { AppSwitcher } from "metabase/nav/components/AppSwitcher";
import { CanAccessSettings, IsAdmin } from "metabase/route-guards";
import { Route } from "metabase/router";
import type { TokenFeature, TokenFeatures } from "metabase-types/api";
import {
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

type RouteMap = Record<
  string,
  { path: string; testPattern: RegExp; role?: string }
>;

export const ossRoutes: RouteMap = {
  root: { path: "", testPattern: /site name/i },
  general: { path: "/general", testPattern: /site name/i },
  email: { path: "/email", testPattern: /SMTP/i },
  slack: {
    path: "/slack",
    testPattern: /Create a Slack app and connect to it/i,
  },
  webhooks: { path: "/webhooks", testPattern: /Configure webhooks/i },
  authentication: {
    path: "/authentication",
    testPattern: /Sign in with Google/i,
  },
  google: {
    path: "/authentication/google",
    testPattern: /application client ID/i,
  },
  ldap: { path: "/authentication/ldap", testPattern: /Server Settings/i },
  apiKeys: {
    path: "/authentication/api-keys",
    testPattern: /Create API keys to let users authenticate/i,
  },
  maps: { path: "/maps", testPattern: /Map tile server public URL/i },
  localization: { path: "/localization", testPattern: /Instance language/i },
  uploads: {
    path: "/uploads",
    testPattern: /Allow people to upload data to Collections/i,
  },
  publicSharing: {
    path: "/public-sharing",
    testPattern: /Enable Public Sharing/i,
  },
  license: { path: "/license", testPattern: /Looking for more/i },
  appearance: {
    path: "/appearance",
    testPattern: /Make Metabase look like you/i,
  },
  cloud: { path: "/cloud", testPattern: /Migrate to Metabase Cloud/i },
  remoteSync: {
    path: "/git-sync",
    testPattern: /Manage your Metabase content in Git/i,
  },
};

export const enterpriseRoutes: RouteMap = {
  license: { path: "/license", testPattern: /License/i, role: "heading" },
};

export const premiumRoutes: RouteMap = {
  saml: {
    path: "/authentication/saml",
    testPattern: /Identity provider \(IdP\) configuration/i,
  },
  jwt: { path: "/authentication/jwt", testPattern: /Server Settings/i },
};

export const upsellRoutes: RouteMap = {
  appearance: { path: "/whitelabel", testPattern: /Color palette/i },
  branding: { path: "/whitelabel/branding", testPattern: /Color palette/i },
  concealMetabase: {
    path: "/whitelabel/conceal-metabase",
    testPattern: /Application Name/i,
  },
};

export const routeObjtoArray = (map: RouteMap) => {
  return Object.entries(map).map(([name, { path, testPattern, role }]) => ({
    name,
    path,
    testPattern,
    role,
  }));
};

export const setup = async ({
  enterprisePlugins,
  hasTokenFeatures = false,
  isAdmin = true,
  features = {},
  initialRoute = "",
  waitForLayout = true,
  withAdminApp = false,
}: {
  enterprisePlugins?: Parameters<typeof setupEnterpriseOnlyPlugin>[0][] | "*";
  hasTokenFeatures?: boolean;
  isAdmin?: boolean;
  features?: Partial<TokenFeatures>;
  initialRoute?: string;
  waitForLayout?: boolean;
  /**
   * Mount the whole admin route tree, guards included, next to a home page
   * that has the app switcher, and start on that home page.
   */
  withAdminApp?: boolean;
}) => {
  const tokenFeatures = createMockTokenFeatures({});
  if (hasTokenFeatures) {
    // all or nothing token features
    Object.keys(tokenFeatures).forEach((feature) => {
      // Unjustified type cast. FIXME
      tokenFeatures[feature as TokenFeature] = true;
    });
  }
  const settings = createMockSettings({
    "has-user-setup": true,
    "token-features": {
      ...tokenFeatures,
      ...features,
    },
  });
  setupSettingEndpoint({
    settingKey: "version-info",
    settingValue: settings["version-info"],
  });
  setupPropertiesEndpoints(settings);
  setupSettingsEndpoints([]);
  setupEmailEndpoints();
  setupWebhookChannelsEndpoint();
  setupApiKeyEndpoints([]);
  setupGroupsEndpoint([]);
  setupDatabasesEndpoints([]);
  if (withAdminApp) {
    // The admin shell checks for deprecated database engines and outdated SDK host apps.
    setupEnginesEndpoint({});
    setupSdkReactVersionNoticeEndpoints();
  }
  setupTimezonesEndpoint(["Europe/Paris", "US/Mountain", "UTC"]);
  setupSlackManifestEndpoint();
  setupSlackAppInfoEndpoint();
  setupUploadManagementEndpoint([]);
  setupRemoteSyncDirtyEndpoint();
  setupRemoteSyncHasSyncedContentEndpoint();
  setupRemoteSyncIsDirtyEndpoint();
  setupRemoteSyncWorktreesEndpoint();
  setupUserKeyValueEndpoints({
    namespace: "user_acknowledgement",
    key: "upsell-dev_instances",
    value: true,
  });
  setupUserKeyValueEndpoints({
    namespace: "user_acknowledgement",
    key: "upsell-remote-sync-dev-instance",
    value: true,
  });

  setupNotificationChannelsEndpoints({
    email: { configured: false },
    slack: { configured: false },
  });
  fetchMock.get("path:/api/ee/security-center/advisories", {
    last_checked_at: null,
    last_sync_attempted_at: null,
    last_sync_error: null,
    advisories: [],
  });
  fetchMock.get("path:/api/cloud-migration", { status: 204 });
  fetchMock.get("path:/api/ee/sso/oidc", []);
  setupLibraryEndpoints();
  setupCollectionsEndpoints({ collections: [] });
  setupCollectionItemsEndpoint({
    collection: { id: "root" },
    collectionItems: [],
  });

  const user = createMockUser({
    is_superuser: isAdmin,
  });

  const initialState = createMockState({
    currentUser: user,
    settings: mockSettings(settings),
    ...(withAdminApp && {
      admin: createMockAdminState({
        app: createMockAdminAppState({ paths: getAdminPaths() }),
      }),
    }),
  });

  if (enterprisePlugins) {
    if (enterprisePlugins === "*") {
      setupEnterprisePlugins();
    } else {
      enterprisePlugins.forEach(setupEnterpriseOnlyPlugin);
    }
    setupTokenStatusEndpoint({ valid: hasTokenFeatures });
  }

  const { wrapper, store, router } = getTestStoreAndWrapper({
    storeInitialState: initialState,
    withRouter: true,
    initialRoute: withAdminApp ? "/" : `/admin/settings${initialRoute}`,
  });

  testingLibraryRender(
    <>
      {withAdminApp ? (
        <>
          <Route path="/" element={<AppSwitcher />} />
          {getAdminRoutes(store, CanAccessSettings, IsAdmin)}
        </>
      ) : (
        <Route path="admin/settings">{getSettingsRoutes(store)}</Route>
      )}
      <Route
        path="unauthorized"
        element={<div data-testid="unauthorized-page">Unauthorized</div>}
      />
    </>,
    { wrapper },
  );

  if (waitForLayout && !withAdminApp) {
    await screen.findByTestId("admin-layout-content");
  }

  return { router };
};
