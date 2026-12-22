import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionItemsEndpoint,
  setupCustomVizPluginsEndpoint,
  setupPropertiesEndpoints,
  setupRemoteSyncCurrentTaskEndpoint,
  setupRemoteSyncHasSyncedContentEndpoint,
  setupRemoteSyncHasSyncedContentEndpointError,
  setupRemoteSyncSettingsEndpoint,
  setupRemoteSyncSettingsEndpointError,
  setupRemoteSyncTestConnectionEndpoint,
  setupRemoteSyncWorktreesEndpoint,
  setupRemoteSyncWorktreesEndpointError,
  setupRootCollectionItemsEndpoint,
  setupSettingsEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { useGetSettingsQuery } from "metabase/settings";
import type {
  CollectionItem,
  CustomVizPlugin,
  GitSyncMode,
  RemoteSyncTaskId,
  RemoteSyncType,
  RemoteSyncWorktree,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockCustomVizPlugin,
  createMockRemoteSyncCardData,
  createMockRemoteSyncDashboardData,
  createMockRemoteSyncItem,
  createMockRemoteSyncUnsyncedDependenciesErrorData,
  createMockRemoteSyncWorktree,
  createMockSettingDefinition,
  createMockSettings,
  createMockTokenFeatures,
  createMockUpdateRemoteSyncSettingsResponse,
  createMockUser,
} from "metabase-types/api/mocks";

import { SettingsForm } from "./SettingsForm";

const REPOSITORY_URL = "https://github.com/acme/metabase.git";
const FOLDER_URL = "file:///srv/metabase";

const UNSYNCED_DEPENDENCIES_ERROR =
  createMockRemoteSyncUnsyncedDependenciesErrorData({
    unsynced_dependencies: [
      createMockRemoteSyncItem({
        model: "card",
        data: createMockRemoteSyncCardData({
          name: "Revenue",
          collection_id: 31,
          collection: createMockCollection({
            id: 31,
            name: "Reports",
            effective_ancestors: [
              createMockCollection({ id: 30, name: "Sales" }),
            ],
          }),
        }),
        used_by: [
          createMockRemoteSyncItem({
            model: "dashboard",
            data: createMockRemoteSyncDashboardData({ name: "Overview" }),
          }),
        ],
      }),
    ],
  });

const MARKETING = createMockCollectionItem({
  id: 20,
  name: "Marketing",
  model: "collection",
});
const LIBRARY = createMockCollectionItem({
  id: 10,
  name: "Library",
  model: "collection",
  type: "library",
  is_remote_synced: false,
});
const SALES = createMockCollectionItem({
  id: 30,
  name: "Sales",
  model: "collection",
});
const SECOND_TENANT_COLLECTION = createMockCollectionItem({
  id: 40,
  name: "Second Tenant Collection",
  model: "collection",
  namespace: "shared-tenant-collection",
});
const SYNCABLE_TENANT_COLLECTION = createMockCollectionItem({
  id: 50,
  name: "Syncable Tenant Collection",
  model: "collection",
  namespace: "shared-tenant-collection",
});
type SetupOpts = {
  triggeredFrom?: "admin-settings" | "data-studio";
  isEnabled?: boolean;
  mode?: GitSyncMode;
  url?: string;
  branch?: string | null;
  syncType?: RemoteSyncType | null;
  collections?: CollectionItem[];
  hasWorktreesError?: boolean;
  hasSyncedContent?: boolean;
  hasSyncedContentError?: boolean;
  showMetabaseLinks?: boolean;
  autoImportRate?: number | null;
  tenantCollections?: CollectionItem[];
  settingsTaskId?: RemoteSyncTaskId;
  hasSettingsError?: boolean;
  hasUnsyncedDependenciesError?: boolean;
  worktrees?: RemoteSyncWorktree[];
  branchReadOnly?: boolean;
  markOfficial?: boolean;
  hasCustomViz?: boolean;
  syncCustomViz?: boolean;
  customVizPlugins?: CustomVizPlugin[];
};

// The app subscribes to the session properties at its root, so they refetch
// once a mutation invalidates them.
function SessionPropertiesSubscription() {
  useGetSettingsQuery();
  return null;
}

function setup({
  triggeredFrom = "admin-settings",
  isEnabled = false,
  mode = "git",
  url = REPOSITORY_URL,
  branch = "main",
  syncType = "read-write",
  collections = [MARKETING],
  hasWorktreesError = false,
  hasSyncedContent = false,
  hasSyncedContentError = false,
  showMetabaseLinks = true,
  autoImportRate = 5,
  tenantCollections,
  settingsTaskId,
  hasSettingsError = false,
  hasUnsyncedDependenciesError = false,
  worktrees = [],
  branchReadOnly = false,
  markOfficial = true,
  hasCustomViz = false,
  syncCustomViz = false,
  customVizPlugins = [],
}: SetupOpts = {}) {
  const settings = createMockSettings({
    "show-metabase-links": showMetabaseLinks,
    "token-features": createMockTokenFeatures({
      whitelabel: !showMetabaseLinks,
      "custom-viz-available": hasCustomViz,
    }),
    "use-tenants": tenantCollections != null,
    "git-sync-enabled": isEnabled,
    "git-sync-mode": mode,
    "git-sync-url": isEnabled ? url : "",
    "git-sync-type": syncType,
    "git-sync-branch": isEnabled ? branch : null,
    "git-sync-auto-import-rate": autoImportRate,
    "git-sync-branch-read-only": branchReadOnly,
    "git-sync-mark-official": markOfficial,
    "git-sync-custom-viz": syncCustomViz,
  });
  const onSaved = jest.fn<void, []>();
  let serverSettings = settings;

  setupPropertiesEndpoints(() => serverSettings);
  setupSettingsEndpoints(
    (
      [
        "git-sync-url",
        "git-sync-token",
        "git-sync-type",
        "git-sync-branch",
        "git-sync-auto-import",
        "git-sync-branch-read-only",
        "git-sync-mark-official",
      ] as const
    ).map((key) => createMockSettingDefinition({ key, value: settings[key] })),
  );
  if (tenantCollections != null) {
    setupRootCollectionItemsEndpoint({
      rootCollectionItems: collections,
      tenantRootItems: tenantCollections,
    });
  } else {
    setupCollectionItemsEndpoint({
      collection: { id: "root" },
      collectionItems: collections,
    });
  }
  setupRemoteSyncCurrentTaskEndpoint();
  setupCustomVizPluginsEndpoint(customVizPlugins);
  if (hasSyncedContentError) {
    setupRemoteSyncHasSyncedContentEndpointError();
  } else {
    setupRemoteSyncHasSyncedContentEndpoint({
      has_synced_content: hasSyncedContent,
    });
  }
  if (hasWorktreesError) {
    setupRemoteSyncWorktreesEndpointError();
  } else {
    setupRemoteSyncWorktreesEndpoint(worktrees);
  }
  setupRemoteSyncTestConnectionEndpoint();
  if (hasSettingsError) {
    setupRemoteSyncSettingsEndpointError();
  } else if (hasUnsyncedDependenciesError) {
    setupRemoteSyncSettingsEndpointError(UNSYNCED_DEPENDENCIES_ERROR);
  } else {
    setupRemoteSyncSettingsEndpoint(() => {
      serverSettings = { ...serverSettings, "git-sync-enabled": true };
      return createMockUpdateRemoteSyncSettingsResponse(
        settingsTaskId != null ? { task_id: settingsTaskId } : {},
      );
    });
  }

  const settingsState = mockSettings(settings);
  if (!showMetabaseLinks) {
    setupEnterpriseOnlyPlugin("whitelabel");
  }

  renderWithProviders(
    <>
      <SessionPropertiesSubscription />
      <SettingsForm triggeredFrom={triggeredFrom} onSaved={onSaved} />
    </>,
    {
      withRouter: true,
      withUndos: true,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
        settings: settingsState,
      }),
    },
  );

  return { onSaved };
}

function getSettingsRequestBodies() {
  return Promise.all(
    fetchMock.callHistory
      .calls("path:/api/ee/remote-sync/settings")
      .map((call) => call.request?.json()),
  );
}

async function getSettingsRequestBody() {
  const [body] = await getSettingsRequestBodies();
  return body;
}

describe("SettingsForm", () => {
  afterEach(() => {
    reinitialize();
  });

  it("keeps the warning but hides the docs link when Metabase links are disabled", async () => {
    setup({
      hasSyncedContent: true,
      syncType: "read-only",
      showMetabaseLinks: false,
    });
    await screen.findByRole("radio", { name: /Read-only/ });
    expect(screen.getByRole("alert")).toHaveTextContent(
      "Existing content may be overwritten",
    );
    expect(
      within(screen.getByRole("alert")).queryByRole("link", {
        name: "Learn more",
      }),
    ).not.toBeInTheDocument();
  });

  it("warns about existing content below the sync type radios", async () => {
    setup({ hasSyncedContent: true, syncType: "read-only" });
    await screen.findByRole("radio", { name: /Read-only/ });
    expect(screen.getByRole("alert")).toHaveTextContent(
      "Existing content may be overwritten",
    );
    expect(screen.getByRole("alert")).toHaveTextContent(
      "Saving these settings will pull content from the repository. Existing content managed by Git sync may be replaced or deleted.",
    );
    expect(
      within(screen.getByRole("alert")).getByRole("link", {
        name: "Learn more",
      }),
    ).toHaveAttribute(
      "href",
      expect.stringContaining(
        "/data-modeling/semantic-layer/git-integration.html",
      ),
    );
  });

  it("shows the warning in the Data Studio form", async () => {
    setup({
      triggeredFrom: "data-studio",
      hasSyncedContent: true,
      syncType: "read-only",
    });
    await screen.findByRole("radio", { name: /Read-only/ });
    expect(screen.getByRole("alert")).toHaveTextContent(
      "Existing content may be overwritten",
    );
  });

  it("loads the content check before selecting read-only", async () => {
    setup({ isEnabled: true, syncType: "read-write" });
    await screen.findByRole("radio", {
      name: /Read-write/,
    });
    expect(
      fetchMock.callHistory.called(
        "path:/api/ee/remote-sync/has-synced-content",
      ),
    ).toBe(true);
  });

  it("shows an error when the content check cannot be loaded", async () => {
    setup({ hasSyncedContentError: true });
    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    expect(
      screen.queryByRole("radio", { name: /Read-only/ }),
    ).not.toBeInTheDocument();
  });

  it("sets up git integration for Library, transforms, and chosen collections", async () => {
    const { onSaved } = setup({ collections: [LIBRARY, MARKETING] });

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(screen.getByRole("radio", { name: /Read-write/ }));
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    expect(
      await screen.findByRole("switch", { name: /Protect the main branch/ }),
    ).not.toBeChecked();
    await userEvent.click(
      await screen.findByRole("switch", { name: "Marketing" }),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    expect(
      await screen.findByText("Git integration settings saved"),
    ).toBeInTheDocument();
    expect(
      await screen.findByRole("button", { name: "Save changes" }),
    ).toBeInTheDocument();
    expect(await getSettingsRequestBody()).toEqual({
      "git-sync-url": REPOSITORY_URL,
      "git-sync-type": "read-write",
      "git-sync-branch": null,
      "git-sync-auto-import": true,
      "git-sync-branch-read-only": false,
      "git-sync-mark-official": true,
      "git-sync-transforms": true,
      collections: { [LIBRARY.id]: true, [MARKETING.id]: true },
    });
  });

  it("protects main branch of new setups when asked", async () => {
    const { onSaved } = setup();

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(screen.getByRole("radio", { name: /Read-write/ }));
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    await userEvent.click(
      await screen.findByRole("switch", { name: /Protect the main branch/ }),
    );
    expect(
      screen.queryByRole("switch", { name: /Pull changes automatically/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("switch", { name: "Marketing" }),
    ).not.toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    expect(await getSettingsRequestBody()).toEqual({
      "git-sync-url": REPOSITORY_URL,
      "git-sync-type": "read-write",
      "git-sync-branch": null,
      "git-sync-auto-import": true,
      "git-sync-branch-read-only": true,
      "git-sync-mark-official": true,
      collections: null,
    });
  });

  it("stops marking synced content as official when asked", async () => {
    const { onSaved } = setup();

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    const markOfficialSwitch = await screen.findByRole("switch", {
      name: /Mark synced content as official/,
    });
    expect(markOfficialSwitch).toBeChecked();
    await userEvent.click(markOfficialSwitch);
    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    expect(await getSettingsRequestBody()).toMatchObject({
      "git-sync-mark-official": false,
    });
  });

  it("marks synced content of new setups as official whatever is stored", async () => {
    const { onSaved } = setup({ isEnabled: false, markOfficial: false });

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    expect(
      await screen.findByRole("switch", {
        name: /Mark synced content as official/,
      }),
    ).toBeChecked();
    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    expect(await getSettingsRequestBody()).toMatchObject({
      "git-sync-mark-official": true,
    });
  });

  it("keeps synced content of existing setups unmarked as official", async () => {
    setup({ isEnabled: true, markOfficial: false });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );
    expect(
      await screen.findByRole("switch", {
        name: /Mark synced content as official/,
      }),
    ).not.toBeChecked();
  });

  it("keeps synced content of existing setups marked as official", async () => {
    setup({ isEnabled: true, markOfficial: true });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );
    expect(
      await screen.findByRole("switch", {
        name: /Mark synced content as official/,
      }),
    ).toBeChecked();
  });

  it("keeps main branch of existing read-write setups unprotected", async () => {
    setup({ isEnabled: true });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );

    expect(
      await screen.findByRole("switch", { name: /Protect the main branch/ }),
    ).not.toBeChecked();
    expect(
      screen.getByRole("switch", { name: "Marketing" }),
    ).toBeInTheDocument();
  });

  it("keeps main branch of existing setups protected", async () => {
    setup({ isEnabled: true, branchReadOnly: true });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );
    expect(
      await screen.findByRole("switch", { name: /Protect the main branch/ }),
    ).toBeChecked();
  });

  it.each([
    {
      syncType: "read-write" as const,
      radio: /Read-write/,
    },
    { syncType: "read-only" as const, radio: /Read-only/ },
    { syncType: null, radio: /Read-only/ },
  ])(
    "preselects saved sync type, or read-only when none is saved, while git integration is off: $syncType",
    async ({ syncType, radio }) => {
      setup({ syncType });

      expect(await screen.findByRole("radio", { name: radio })).toBeChecked();
    },
  );

  it("saves existing read-only setups as read-only", async () => {
    const { onSaved } = setup({ isEnabled: true, syncType: "read-only" });

    expect(
      await screen.findByRole("radio", { name: /Read-only/ }),
    ).toBeChecked();
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    const branchInput = await screen.findByLabelText("Branch");
    await userEvent.clear(branchInput);
    await userEvent.type(branchInput, "develop");
    await userEvent.click(screen.getByRole("button", { name: "Save changes" }));

    await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    expect(await getSettingsRequestBody()).toMatchObject({
      "git-sync-type": "read-only",
      "git-sync-branch": "develop",
      collections: null,
    });
  });

  it("shows error when worktrees can't be loaded", async () => {
    setup({ hasWorktreesError: true });

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    expect(screen.queryByLabelText("Repository URL")).not.toBeInTheDocument();
  });

  it("sets up read-only sync after switching back from read-write", async () => {
    const { onSaved } = setup();

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(screen.getByLabelText(/Read-write/));
    await userEvent.click(screen.getByLabelText(/Read-only/));
    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    expect(await getSettingsRequestBody()).toMatchObject({
      "git-sync-type": "read-only",
      collections: null,
    });
  });

  it("disables setup until a repository URL is given (metabase#65653)", async () => {
    setup();

    const setUpButton = await screen.findByRole("button", {
      name: "Set up git integration",
    });
    expect(setUpButton).toBeDisabled();

    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    await userEvent.type(await screen.findByLabelText(/Branch/), "develop");
    expect(setUpButton).toBeDisabled();

    await userEvent.type(
      screen.getByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    expect(setUpButton).toBeEnabled();
  });

  it("shows the error when the repository can't be reached", async () => {
    const { onSaved } = setup({ hasSettingsError: true });

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      "file:///tmp/no-such-repository/.git",
    );
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Couldn't reach the repository",
    );
    expect(await getSettingsRequestBody()).toMatchObject({
      "git-sync-url": "file:///tmp/no-such-repository/.git",
    });
    expect(
      screen.queryByText("Git integration settings saved"),
    ).not.toBeInTheDocument();
    expect(onSaved).not.toHaveBeenCalled();
  });

  it("pulls read-only instances once saved and shows pull progress", async () => {
    const { onSaved } = setup({ settingsTaskId: 1 });

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(screen.getByRole("radio", { name: /Read-only/ }));
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));

    expect(
      await screen.findByRole("switch", { name: /Pull changes automatically/ }),
    ).toBeChecked();
    expect(
      screen.queryByRole("switch", { name: "Marketing" }),
    ).not.toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    expect(await screen.findByText("Pulling changes")).toBeInTheDocument();
    expect(onSaved).not.toHaveBeenCalled();
    expect(await getSettingsRequestBody()).toMatchObject({
      "git-sync-type": "read-only",
      "git-sync-auto-import": true,
      collections: null,
    });
  });

  it("allows publishing from git while git integration is off, whatever worktrees exist", async () => {
    setup({ worktrees: [createMockRemoteSyncWorktree()] });

    expect(
      await screen.findByRole("radio", { name: /Read-only/ }),
    ).toBeEnabled();
  });

  it("blocks publishing from git while worktrees exist", async () => {
    setup({
      isEnabled: true,
      worktrees: [createMockRemoteSyncWorktree()],
    });

    expect(
      await screen.findByText(/Delete the worktrees first/),
    ).toBeInTheDocument();
    expect(screen.getByRole("radio", { name: /Read-only/ })).toBeDisabled();
  });

  it("keeps automatic pulls off for existing setups that turned them off", async () => {
    setup({
      isEnabled: true,
      syncType: "read-only",
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );

    expect(
      await screen.findByRole("switch", { name: /Pull changes automatically/ }),
    ).not.toBeChecked();
  });

  it("describes how advanced settings sync for current form values", async () => {
    setup({
      isEnabled: true,
      syncType: "read-only",
    });

    expect(
      await screen.findByText("Pulls changes from main when you pull them."),
    ).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    await userEvent.click(
      await screen.findByRole("switch", { name: /Pull changes automatically/ }),
    );
    expect(
      screen.getByText("Checks main for changes every 5 minutes."),
    ).toBeInTheDocument();

    await userEvent.click(screen.getByRole("radio", { name: /Read-write/ }));
    expect(
      screen.getByText("Pushes and pulls changes on main when you choose to."),
    ).toBeInTheDocument();

    await userEvent.clear(screen.getByLabelText("Branch"));
    expect(
      screen.getByText(
        "Pushes and pulls changes on the default branch when you choose to.",
      ),
    ).toBeInTheDocument();
  });

  it("leaves out pull interval when its setting has no value", async () => {
    setup({ isEnabled: true, syncType: "read-only", autoImportRate: null });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );

    expect(
      await screen.findByText("Checks the branch for changes regularly."),
    ).toBeInTheDocument();
  });

  it("explains how often read-only instances pull changes", async () => {
    setup({
      isEnabled: true,
      syncType: "read-only",
      autoImportRate: 15,
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );

    expect(
      await screen.findByText(
        "Checks the branch for changes every 15 minutes.",
      ),
    ).toBeInTheDocument();
  });

  it.each([
    { syncType: "read-only" as const, isPullOffered: true },
    { syncType: "read-write" as const, isPullOffered: false },
  ])(
    "offers pulling changes on demand to $syncType instances: $isPullOffered",
    async ({ syncType, isPullOffered }) => {
      setup({
        isEnabled: true,
        syncType,
      });

      await userEvent.click(
        await screen.findByRole("button", { name: "Advanced" }),
      );

      expect(
        await screen.findByRole("button", { name: "Turn off git integration" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Pull changes now" }) != null,
      ).toBe(isPullOffered);
    },
  );

  it("offers no actions until git integration is set up", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );

    expect(
      await screen.findByRole("textbox", { name: /Branch/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Turn off git integration" }),
    ).not.toBeInTheDocument();
  });

  it("lists shared tenant collections and syncs the chosen ones", async () => {
    const { onSaved } = setup({
      isEnabled: true,
      tenantCollections: [SECOND_TENANT_COLLECTION, SYNCABLE_TENANT_COLLECTION],
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );
    expect(
      await screen.findByText("Shared tenant collections to sync"),
    ).toBeInTheDocument();
    expect(
      await screen.findByRole("switch", { name: "Second Tenant Collection" }),
    ).not.toBeChecked();
    await userEvent.click(
      screen.getByRole("switch", { name: "Syncable Tenant Collection" }),
    );
    await userEvent.click(screen.getByRole("button", { name: "Save changes" }));

    await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    const body = await getSettingsRequestBody();
    expect(body.collections).toEqual({
      [SYNCABLE_TENANT_COLLECTION.id]: true,
    });
  });

  it("syncs Library and transforms when asked", async () => {
    setup({
      isEnabled: true,
      collections: [LIBRARY, MARKETING],
    });

    await userEvent.click(await screen.findByLabelText("Sync the Library"));
    await userEvent.click(screen.getByLabelText("Sync transforms"));
    await userEvent.click(screen.getByRole("button", { name: "Save changes" }));

    const body = await getSettingsRequestBody();
    expect(body).toMatchObject({
      "git-sync-transforms": true,
      collections: { [LIBRARY.id]: true },
    });
  });

  it("syncs custom visualizations of new setups", async () => {
    setup({ hasCustomViz: true });

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(screen.getByRole("radio", { name: /Read-write/ }));
    expect(
      await screen.findByLabelText("Sync custom visualizations"),
    ).toBeChecked();
    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    expect(await getSettingsRequestBody()).toMatchObject({
      "git-sync-custom-viz": true,
    });
  });

  it("doesn't sync custom visualizations of new setups that have plugins uploaded here", async () => {
    setup({
      hasCustomViz: true,
      customVizPlugins: [
        createMockCustomVizPlugin({ bundle_hash: null, dev_only: true }),
        createMockCustomVizPlugin({ id: 2, identifier: "uploaded" }),
      ],
    });

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(screen.getByRole("radio", { name: /Read-write/ }));
    expect(
      await screen.findByLabelText("Sync custom visualizations"),
    ).not.toBeChecked();
    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    expect(await getSettingsRequestBody()).toMatchObject({
      "git-sync-custom-viz": false,
    });
  });

  it("syncs custom visualizations of new setups that have only dev plugins", async () => {
    setup({
      hasCustomViz: true,
      customVizPlugins: [
        createMockCustomVizPlugin({ bundle_hash: null, dev_only: true }),
      ],
    });

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(screen.getByRole("radio", { name: /Read-write/ }));
    expect(
      await screen.findByLabelText("Sync custom visualizations"),
    ).toBeChecked();
  });

  it("syncs custom visualizations of existing setups that didn't sync them when asked", async () => {
    setup({ isEnabled: true, hasCustomViz: true, syncCustomViz: false });

    const customVizSwitch = await screen.findByLabelText(
      "Sync custom visualizations",
    );
    expect(customVizSwitch).not.toBeChecked();
    await userEvent.click(customVizSwitch);
    await userEvent.click(screen.getByRole("button", { name: "Save changes" }));

    expect(await getSettingsRequestBody()).toMatchObject({
      "git-sync-custom-viz": true,
    });
  });

  it("leaves custom visualization sync alone without custom visualizations", async () => {
    setup({ isEnabled: true, hasCustomViz: false });

    await userEvent.click(await screen.findByLabelText("Sync transforms"));
    expect(
      screen.queryByLabelText("Sync custom visualizations"),
    ).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Save changes" }));

    expect(await getSettingsRequestBody()).not.toHaveProperty(
      "git-sync-custom-viz",
    );
  });

  it("tests repository connection", async () => {
    setup();

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Test connection" }),
    );

    await waitFor(() =>
      expect(
        fetchMock.callHistory.called(
          "path:/api/ee/remote-sync/test-connection",
        ),
      ).toBe(true),
    );
    const [call] = fetchMock.callHistory.calls(
      "path:/api/ee/remote-sync/test-connection",
    );
    expect(await call?.request?.json()).toEqual({
      "git-sync-url": REPOSITORY_URL,
    });
  });

  it("offers to sync collections that synced content depends on", async () => {
    const { onSaved } = setup({
      isEnabled: true,
      collections: [MARKETING, SALES],
      hasUnsyncedDependenciesError: true,
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );
    await userEvent.click(
      await screen.findByRole("switch", { name: "Marketing" }),
    );
    await userEvent.click(screen.getByRole("button", { name: "Save changes" }));

    const modal = await screen.findByRole("dialog");
    expect(within(modal).getByRole("link", { name: "Sales" })).toHaveAttribute(
      "href",
      "/collection/30-sales",
    );
    expect(
      within(modal).getByRole("link", { name: "Revenue" }),
    ).toHaveAttribute("href", "/question/1-revenue");
    expect(
      within(modal).getByRole("link", { name: "Overview" }),
    ).toHaveAttribute("href", "/dashboard/1-overview");
    expect(within(modal).getByText(/Used by/)).toHaveTextContent(
      "Used by Overview",
    );
    expect(onSaved).not.toHaveBeenCalled();

    await userEvent.click(
      within(modal).getByRole("switch", { name: "Sync Sales" }),
    );
    await userEvent.click(
      within(modal).getByRole("button", { name: "Save changes" }),
    );

    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls("path:/api/ee/remote-sync/settings"),
      ).toHaveLength(2),
    );
    const [firstBody, secondBody] = await getSettingsRequestBodies();
    expect(firstBody).toMatchObject({ collections: { [MARKETING.id]: true } });
    expect(secondBody).toMatchObject({
      collections: { [MARKETING.id]: true, [SALES.id]: true },
    });
    expect(onSaved).not.toHaveBeenCalled();
  });

  describe("folder mode", () => {
    const FOLDER_OPTS: SetupOpts = {
      isEnabled: true,
      mode: "folder",
      url: FOLDER_URL,
      branch: null,
      syncType: "read-only",
    };

    it("shows the folder URL without the token or the sync type", async () => {
      setup(FOLDER_OPTS);

      const urlInput = await screen.findByLabelText("Folder URL");
      expect(urlInput).toHaveValue(FOLDER_URL);
      expect(urlInput).toBeEnabled();
      expect(screen.queryByLabelText("Access token")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("radio", { name: /Read-only/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("radio", { name: /Read-write/ }),
      ).not.toBeInTheDocument();
    });

    it("offers automatic and manual pulls among advanced settings", async () => {
      setup(FOLDER_OPTS);

      await userEvent.click(
        await screen.findByRole("button", { name: "Advanced" }),
      );

      expect(
        await screen.findByRole("switch", {
          name: /Pull changes automatically/,
        }),
      ).toBeInTheDocument();
      expect(
        screen.getByText("Checks the folder for changes every 5 minutes."),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Pull changes now" }),
      ).toBeInTheDocument();
      expect(screen.queryByLabelText("Branch")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Turn off git integration" }),
      ).not.toBeInTheDocument();
    });

    it("offers no manual pull until a folder is set up", async () => {
      setup({ ...FOLDER_OPTS, isEnabled: false });

      await userEvent.click(
        await screen.findByRole("button", { name: "Advanced" }),
      );

      expect(
        await screen.findByRole("switch", {
          name: /Pull changes automatically/,
        }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Pull changes now" }),
      ).not.toBeInTheDocument();
    });

    it("stops marking synced folder content as official when asked", async () => {
      const { onSaved } = setup({ ...FOLDER_OPTS, isEnabled: false });

      await userEvent.type(
        await screen.findByLabelText("Folder URL"),
        FOLDER_URL,
      );
      await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
      await userEvent.click(
        await screen.findByRole("switch", {
          name: /Mark synced content as official/,
        }),
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Set up git integration" }),
      );

      await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
      expect(await getSettingsRequestBody()).toMatchObject({
        "git-sync-url": FOLDER_URL,
        "git-sync-mark-official": false,
      });
    });

    it("calls onSaved when folder setup is submitted", async () => {
      const { onSaved } = setup({ ...FOLDER_OPTS, isEnabled: false });

      await userEvent.type(
        await screen.findByLabelText("Folder URL"),
        FOLDER_URL,
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Set up git integration" }),
      );

      await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    });

    it("describes automatic pulls of the folder", async () => {
      setup(FOLDER_OPTS);

      expect(
        await screen.findByText(
          "Pulls changes from the folder when you pull them.",
        ),
      ).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
      await userEvent.click(
        await screen.findByRole("switch", {
          name: /Pull changes automatically/,
        }),
      );

      expect(
        screen.getAllByText("Checks the folder for changes every 5 minutes."),
      ).toHaveLength(2);
    });

    it("ignores saved branch in pull description", async () => {
      setup({ ...FOLDER_OPTS, branch: "main" });

      expect(
        await screen.findByText(
          "Pulls changes from the folder when you pull them.",
        ),
      ).toBeInTheDocument();
    });

    it("calls onSaved when change to automatic pulls is submitted", async () => {
      const { onSaved } = setup(FOLDER_OPTS);

      await userEvent.click(
        await screen.findByRole("button", { name: "Advanced" }),
      );
      await userEvent.click(
        await screen.findByRole("switch", {
          name: /Pull changes automatically/,
        }),
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Save changes" }),
      );

      await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    });

    it("shows the folder URL, Test connection and automatic pulls in the modal", async () => {
      setup({ ...FOLDER_OPTS, triggeredFrom: "data-studio" });

      expect(await screen.findByLabelText("Folder URL")).toHaveValue(
        FOLDER_URL,
      );
      expect(
        screen.getByRole("switch", { name: /Pull changes automatically/ }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Test connection" }),
      ).toBeInTheDocument();
      expect(screen.queryByLabelText("Access token")).not.toBeInTheDocument();
      expect(screen.queryByLabelText("Branch")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("radio", { name: /Read-only/ }),
      ).not.toBeInTheDocument();
    });
  });
});
