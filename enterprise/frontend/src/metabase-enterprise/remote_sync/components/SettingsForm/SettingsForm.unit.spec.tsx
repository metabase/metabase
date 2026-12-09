import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupCollectionsWithError,
  setupLibraryEndpoints,
  setupPropertiesEndpoints,
  setupRemoteSyncCurrentTaskEndpoint,
  setupRemoteSyncDirtyEndpoint,
  setupRemoteSyncIsDirtyEndpoint,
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
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { useGetSettingsQuery } from "metabase/settings";
import type {
  Collection,
  CollectionItem,
  GitSyncMode,
  RemoteSyncDirtyItem,
  RemoteSyncTaskId,
  RemoteSyncType,
  RemoteSyncWorktree,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockRemoteSyncCardData,
  createMockRemoteSyncDashboardData,
  createMockRemoteSyncDirtyItem,
  createMockRemoteSyncIsDirtyResponse,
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
const STAGING_FOLDER_URL = "file:///srv/metabase-staging";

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

const LIBRARY = createMockCollectionItem({
  id: 10,
  name: "Library",
  model: "collection",
  type: "library",
});
const MARKETING = createMockCollectionItem({
  id: 20,
  name: "Marketing",
  model: "collection",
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
  syncType?: RemoteSyncType;
  library?: CollectionItem;
  collections?: CollectionItem[];
  dirty?: RemoteSyncDirtyItem[];
  hasWorktreesError?: boolean;
  autoImportRate?: number | null;
  tenantCollections?: CollectionItem[];
  settingsTaskId?: RemoteSyncTaskId;
  hasSettingsError?: boolean;
  hasUnsyncedDependenciesError?: boolean;
  worktrees?: RemoteSyncWorktree[];
  branchReadOnly?: boolean;
  hasOfficialCollectionsFeature?: boolean;
  officialCollections?: Collection[];
  isOfficialCollectionsError?: boolean;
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
  library = LIBRARY,
  collections = [MARKETING],
  dirty = [],
  hasWorktreesError = false,
  autoImportRate = 5,
  tenantCollections,
  settingsTaskId,
  hasSettingsError = false,
  hasUnsyncedDependenciesError = false,
  worktrees = [],
  branchReadOnly = false,
  hasOfficialCollectionsFeature = false,
  officialCollections = [],
  isOfficialCollectionsError = false,
}: SetupOpts = {}) {
  const settings = createMockSettings({
    "use-tenants": tenantCollections != null,
    "git-sync-enabled": isEnabled,
    "git-sync-mode": mode,
    "git-sync-url": isEnabled ? url : "",
    "git-sync-type": syncType,
    "git-sync-branch": isEnabled ? branch : null,
    "git-sync-auto-import-rate": autoImportRate,
    "git-sync-branch-read-only": branchReadOnly,
    "token-features": createMockTokenFeatures({
      official_collections: hasOfficialCollectionsFeature,
    }),
  });
  if (hasOfficialCollectionsFeature) {
    mockSettings(settings);
    setupEnterpriseOnlyPlugin("official_collections");
  }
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
  setupLibraryEndpoints({ hasLibrary: true, library });
  if (isOfficialCollectionsError) {
    setupCollectionsWithError({ error: "Collections could not be loaded" });
  } else {
    setupCollectionsEndpoints({ collections: officialCollections });
  }
  setupRemoteSyncCurrentTaskEndpoint();
  setupRemoteSyncDirtyEndpoint(dirty);
  setupRemoteSyncIsDirtyEndpoint(
    createMockRemoteSyncIsDirtyResponse({ is_dirty: dirty.length > 0 }),
  );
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
        settings: mockSettings(settings),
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

  it("sets up git integration of Library and chosen collections", async () => {
    const { onSaved } = setup();

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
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
      collections: { [LIBRARY.id]: true, [MARKETING.id]: true },
    });
  });

  it("protects main branch of new setups when asked", async () => {
    const { onSaved } = setup();

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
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
      collections: null,
    });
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

  it("warns about unpushed changes without blocking protecting main branch", async () => {
    setup({
      isEnabled: true,
      dirty: [createMockRemoteSyncDirtyItem({ model: "card" })],
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );
    expect(
      screen.queryByText("You have changes that aren't pushed yet"),
    ).not.toBeInTheDocument();
    await userEvent.click(
      await screen.findByRole("switch", { name: /Protect the main branch/ }),
    );

    expect(
      screen.getByText("You have changes that aren't pushed yet"),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        /Once the main branch is protected, they can't be pushed/,
      ),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Save changes" })).toBeEnabled();
  });

  it("warns about unpushed changes without blocking publishing from git", async () => {
    setup({
      isEnabled: true,
      dirty: [createMockRemoteSyncDirtyItem({ model: "card" })],
    });

    await userEvent.click(
      await screen.findByRole("radio", { name: /Publish from Git/ }),
    );

    expect(
      screen.getByText("You have changes that aren't pushed yet"),
    ).toBeInTheDocument();
    expect(
      screen.getByText(/Publishing from git discards them when you save/),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Save changes" })).toBeEnabled();
  });

  it("does not warn about unpushed changes when every change is pushed", async () => {
    setup({ isEnabled: true });

    await userEvent.click(
      await screen.findByRole("radio", { name: /Publish from Git/ }),
    );
    await userEvent.click(
      screen.getByRole("radio", { name: /Use git-backed version control/ }),
    );
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    await userEvent.click(
      await screen.findByRole("switch", { name: /Protect the main branch/ }),
    );

    expect(
      screen.queryByText("You have changes that aren't pushed yet"),
    ).not.toBeInTheDocument();
  });

  it("sets up read-write sync by default while sync is off, whatever type is saved", async () => {
    setup({ syncType: "read-only" });

    expect(
      await screen.findByRole("radio", {
        name: /Use git-backed version control/,
      }),
    ).toBeChecked();
  });

  it("saves existing read-only setups as read-only", async () => {
    const { onSaved } = setup({ isEnabled: true, syncType: "read-only" });

    expect(
      await screen.findByRole("radio", { name: /Publish from Git/ }),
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

  it("sets up read-write sync after switching back from read-only", async () => {
    const { onSaved } = setup();

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      REPOSITORY_URL,
    );
    await userEvent.click(screen.getByLabelText(/Publish from Git/));
    await userEvent.click(
      screen.getByLabelText(/Use git-backed version control/),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    expect(await getSettingsRequestBody()).toMatchObject({
      "git-sync-type": "read-write",
      "git-sync-branch-read-only": false,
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
    await userEvent.click(
      screen.getByRole("radio", { name: /Publish from Git/ }),
    );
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
      await screen.findByRole("radio", { name: /Publish from Git/ }),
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
    expect(
      screen.getByRole("radio", { name: /Publish from Git/ }),
    ).toBeDisabled();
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

    await userEvent.click(
      screen.getByRole("radio", { name: /Use git-backed version control/ }),
    );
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
      library: { ...LIBRARY, is_remote_synced: true },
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

  it("lists old official collections to move to git", async () => {
    mockGetBoundingClientRect();
    setup({
      hasOfficialCollectionsFeature: true,
      officialCollections: [
        createMockCollection({
          id: 60,
          name: "Official reports",
          authority_level: "official",
        }),
      ],
    });

    expect(
      await screen.findByText("Move your old Official collections to git"),
    ).toBeInTheDocument();
    expect(screen.getByText("Official reports")).toBeInTheDocument();
  });

  it("lists official shared tenant collections in their own table", async () => {
    mockGetBoundingClientRect();
    setup({
      hasOfficialCollectionsFeature: true,
      tenantCollections: [SYNCABLE_TENANT_COLLECTION],
      officialCollections: [
        createMockCollection({
          id: 60,
          name: "Official reports",
          authority_level: "official",
        }),
        createMockCollection({
          id: 61,
          name: "Official tenant reports",
          authority_level: "official",
          namespace: "shared-tenant-collection",
        }),
      ],
    });

    const tenantTable = await screen.findByRole("treegrid", {
      name: "Shared tenant collections",
    });
    expect(
      within(tenantTable).getByRole("row", { name: /Official tenant reports/ }),
    ).toBeInTheDocument();
    const table = screen.getByRole("treegrid", { name: "Collections" });
    expect(
      within(table).getByRole("row", { name: /Official reports/ }),
    ).toBeInTheDocument();
    expect(
      within(table).queryByRole("row", { name: /Official tenant reports/ }),
    ).not.toBeInTheDocument();
  });

  it("keeps listing official collections when their top-level collection is turned on", async () => {
    mockGetBoundingClientRect();
    setup({
      hasOfficialCollectionsFeature: true,
      officialCollections: [
        createMockCollection({
          id: 60,
          name: "Official reports",
          authority_level: "official",
          effective_ancestors: [
            createMockCollection({ id: MARKETING.id, name: MARKETING.name }),
          ],
        }),
      ],
    });

    await screen.findByRole("treegrid", { name: "Collections" });
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    await userEvent.click(
      await screen.findByRole("switch", { name: "Marketing" }),
    );

    expect(
      within(screen.getByRole("treegrid", { name: "Collections" })).getByRole(
        "row",
        { name: /Marketing/ },
      ),
    ).toBeInTheDocument();
  });

  it("keeps marking collections with official content when they are turned on", async () => {
    mockGetBoundingClientRect();
    setup({
      hasOfficialCollectionsFeature: true,
      officialCollections: [
        createMockCollection({
          id: 60,
          name: "Official reports",
          authority_level: "official",
          effective_ancestors: [
            createMockCollection({ id: MARKETING.id, name: MARKETING.name }),
          ],
        }),
      ],
    });

    await screen.findByRole("treegrid", { name: "Collections" });
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    const marketingSwitch = await screen.findByRole("switch", {
      name: "Marketing",
    });
    expect(screen.getByText("Official content")).toBeInTheDocument();

    await userEvent.click(marketingSwitch);

    expect(marketingSwitch).toBeChecked();
    expect(screen.getByText("Official content")).toBeInTheDocument();
  });

  it("skips official collections request without official collections feature", async () => {
    setup({
      officialCollections: [
        createMockCollection({
          id: 60,
          name: "Official reports",
          authority_level: "official",
        }),
      ],
    });

    expect(
      await screen.findByRole("radio", { name: /Publish from Git/ }),
    ).toBeInTheDocument();
    expect(fetchMock.callHistory.called("collection-list")).toBe(false);
    expect(
      screen.queryByText("Move your old Official collections to git"),
    ).not.toBeInTheDocument();
  });

  it("shows error when official collections fail to load", async () => {
    setup({
      hasOfficialCollectionsFeature: true,
      isOfficialCollectionsError: true,
    });

    expect(
      await screen.findByText("Collections could not be loaded"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("radio", { name: /Publish from Git/ }),
    ).not.toBeInTheDocument();
  });

  describe("file-system mode", () => {
    const FILE_SYSTEM_OPTS: SetupOpts = {
      isEnabled: true,
      mode: "file-system",
      url: FOLDER_URL,
      branch: null,
      syncType: "read-only",
    };

    it("shows the folder URL without the token or the sync type", async () => {
      setup(FILE_SYSTEM_OPTS);

      const urlInput = await screen.findByLabelText("Folder URL");
      expect(urlInput).toHaveValue(FOLDER_URL);
      expect(urlInput).toBeEnabled();
      expect(screen.queryByLabelText("Access token")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("radio", { name: /Publish from Git/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("radio", { name: /Use git-backed version control/ }),
      ).not.toBeInTheDocument();
    });

    it("skips official collections", async () => {
      setup({
        ...FILE_SYSTEM_OPTS,
        hasOfficialCollectionsFeature: true,
        officialCollections: [
          createMockCollection({
            id: 60,
            name: "Official reports",
            authority_level: "official",
          }),
        ],
      });

      expect(await screen.findByLabelText("Folder URL")).toBeInTheDocument();
      expect(fetchMock.callHistory.called("collection-list")).toBe(false);
      expect(
        screen.queryByText("Move your old Official collections to git"),
      ).not.toBeInTheDocument();
    });

    it("offers automatic and manual pulls among advanced settings", async () => {
      setup(FILE_SYSTEM_OPTS);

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
      setup({ ...FILE_SYSTEM_OPTS, isEnabled: false });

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

    it("sets up git integration of a folder", async () => {
      const { onSaved } = setup({ ...FILE_SYSTEM_OPTS, isEnabled: false });

      await userEvent.type(
        await screen.findByLabelText("Folder URL"),
        FOLDER_URL,
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Set up git integration" }),
      );

      await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
      expect(await getSettingsRequestBodies()).toEqual([
        { "git-sync-url": FOLDER_URL, "git-sync-auto-import": true },
      ]);
    });

    it("describes automatic pulls of the folder", async () => {
      setup(FILE_SYSTEM_OPTS);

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

    it("names the branch folder when a branch is set", async () => {
      setup({ ...FILE_SYSTEM_OPTS, branch: STAGING_FOLDER_URL });

      expect(
        await screen.findByText(
          `Pulls changes from ${STAGING_FOLDER_URL} when you pull them.`,
        ),
      ).toBeInTheDocument();
    });

    it("saves only the folder URL and automatic pulls", async () => {
      const { onSaved } = setup(FILE_SYSTEM_OPTS);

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
      expect(await getSettingsRequestBodies()).toEqual([
        { "git-sync-url": FOLDER_URL, "git-sync-auto-import": true },
      ]);
    });

    it("tests folder connection", async () => {
      setup(FILE_SYSTEM_OPTS);

      await userEvent.click(
        await screen.findByRole("button", { name: "Test connection" }),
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
        "git-sync-url": FOLDER_URL,
      });
    });

    it("shows the folder URL, Test connection and automatic pulls in the modal", async () => {
      setup({ ...FILE_SYSTEM_OPTS, triggeredFrom: "data-studio" });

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
        screen.queryByRole("radio", { name: /Publish from Git/ }),
      ).not.toBeInTheDocument();
    });
  });
});
