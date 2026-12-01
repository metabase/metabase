import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionItemsEndpoint,
  setupPropertiesEndpoints,
  setupRemoteSyncEndpoints,
  setupRemoteSyncSettingsEndpoint,
  setupRemoteSyncSettingsEndpointError,
  setupSettingsEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import type {
  CollectionItem,
  RemoteSyncDirtyItem,
  RemoteSyncTaskId,
  RemoteSyncType,
  RemoteSyncUnsyncedDependenciesErrorData,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockRemoteSyncCardData,
  createMockRemoteSyncDashboardData,
  createMockRemoteSyncDirtyItem,
  createMockRemoteSyncItem,
  createMockRemoteSyncUnsyncedDependenciesErrorData,
  createMockSettingDefinition,
  createMockSettings,
  createMockUser,
} from "metabase-types/api/mocks";

import { SettingsForm } from "./SettingsForm";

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
              createMockCollection({ id: SALES.id, name: SALES.name }),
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

type SetupOpts = {
  isEnabled?: boolean;
  url?: string;
  syncType?: RemoteSyncType;
  collections?: CollectionItem[];
  dirty?: RemoteSyncDirtyItem[];
  autoImportRate?: number;
  settingsTaskId?: RemoteSyncTaskId;
  settingsError?: RemoteSyncUnsyncedDependenciesErrorData;
};

function setup({
  isEnabled = false,
  url = "",
  syncType = "read-write",
  collections = [LIBRARY, MARKETING],
  dirty = [],
  autoImportRate = 5,
  settingsTaskId,
  settingsError,
}: SetupOpts = {}) {
  const settings = createMockSettings({
    "remote-sync-enabled": isEnabled,
    "remote-sync-url": url,
    "remote-sync-type": syncType,
    "remote-sync-branch": isEnabled ? "main" : null,
    "remote-sync-auto-import-rate": autoImportRate,
  });
  const onSaved = jest.fn<void, []>();

  setupPropertiesEndpoints(settings);
  setupSettingsEndpoints(
    (
      [
        "remote-sync-url",
        "remote-sync-token",
        "remote-sync-type",
        "remote-sync-branch",
        "remote-sync-auto-import",
      ] as const
    ).map((key) => createMockSettingDefinition({ key, value: settings[key] })),
  );
  setupCollectionItemsEndpoint({
    collection: { id: "root" },
    collectionItems: collections,
  });
  setupRemoteSyncEndpoints({ dirty, settingsTaskId });
  if (settingsError != null) {
    setupRemoteSyncSettingsEndpointError(settingsError);
  }

  renderWithProviders(
    <SettingsForm triggeredFrom="admin-settings" onSaved={onSaved} />,
    {
      withRouter: true,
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
  it("sets up git integration of Library and chosen collections", async () => {
    const { onSaved } = setup();

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      "https://github.com/acme/metabase.git",
    );
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    await userEvent.click(
      await screen.findByRole("switch", { name: "Marketing" }),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    expect(await getSettingsRequestBody()).toEqual({
      "remote-sync-url": "https://github.com/acme/metabase.git",
      "remote-sync-type": "read-write",
      "remote-sync-branch": null,
      "remote-sync-auto-import": false,
      collections: { [LIBRARY.id]: true, [MARKETING.id]: true },
    });
  });

  it("pulls read-only instances once saved and shows pull progress", async () => {
    const { onSaved } = setup({ settingsTaskId: 1 });

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      "https://github.com/acme/metabase.git",
    );
    await userEvent.click(screen.getByRole("button", { name: "Advanced" }));
    await userEvent.click(
      await screen.findByRole("switch", { name: /Protect the main branch/ }),
    );

    expect(
      screen.queryByRole("switch", { name: "Marketing" }),
    ).not.toBeInTheDocument();
    expect(
      screen.getByRole("switch", { name: /Pull changes automatically/ }),
    ).toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Set up git integration" }),
    );

    expect(await screen.findByText("Pulling changes")).toBeInTheDocument();
    expect(onSaved).not.toHaveBeenCalled();
    expect(await getSettingsRequestBody()).toMatchObject({
      "remote-sync-type": "read-only",
      collections: null,
    });
  });

  it("explains how often read-only instances pull changes", async () => {
    setup({
      isEnabled: true,
      url: "https://github.com/acme/metabase.git",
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

  it("keeps main branch unprotected while changes aren't pushed", async () => {
    setup({
      isEnabled: true,
      url: "https://github.com/acme/metabase.git",
      dirty: [createMockRemoteSyncDirtyItem({ model: "card" })],
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Advanced" }),
    );

    expect(
      await screen.findByRole("switch", { name: /Protect the main branch/ }),
    ).toBeDisabled();
    expect(screen.getByText(/Push your changes first/)).toBeInTheDocument();
  });

  it.each([
    { syncType: "read-only" as const, isPullOffered: true },
    { syncType: "read-write" as const, isPullOffered: false },
  ])(
    "offers pulling changes on demand to $syncType instances: $isPullOffered",
    async ({ syncType, isPullOffered }) => {
      setup({
        isEnabled: true,
        url: "https://github.com/acme/metabase.git",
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

  it("tests repository connection", async () => {
    setup();

    await userEvent.type(
      await screen.findByLabelText("Repository URL"),
      "https://github.com/acme/metabase.git",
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
      "remote-sync-url": "https://github.com/acme/metabase.git",
    });
  });

  it("offers to sync the collections synced content depends on", async () => {
    const { onSaved } = setup({
      isEnabled: true,
      url: "https://github.com/acme/metabase.git",
      collections: [LIBRARY, MARKETING, SALES],
      settingsError: UNSYNCED_DEPENDENCIES_ERROR,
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

    setupRemoteSyncSettingsEndpoint();
    await userEvent.click(
      within(modal).getByRole("switch", { name: "Sync Sales" }),
    );
    await userEvent.click(
      within(modal).getByRole("button", { name: "Save changes" }),
    );

    await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    const [firstBody, secondBody] = await getSettingsRequestBodies();
    expect(firstBody).toMatchObject({ collections: { [MARKETING.id]: true } });
    expect(secondBody).toMatchObject({
      collections: { [MARKETING.id]: true, [SALES.id]: true },
    });
  });
});
