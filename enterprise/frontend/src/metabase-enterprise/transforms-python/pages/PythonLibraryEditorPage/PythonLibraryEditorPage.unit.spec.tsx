import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupPropertiesEndpoints,
  setupRemoteSyncSettingsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { Route } from "metabase/router";
import { refetchSiteSettings } from "metabase/settings";
import { remoteSyncApi } from "metabase-enterprise/api/remote-sync";
import type { PythonLibrary, RemoteSyncType } from "metabase-types/api";
import {
  createMockSettings,
  createMockUpdateRemoteSyncSettingsResponse,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

import { PythonLibraryEditorPage } from "./PythonLibraryEditorPage";

const LIBRARY_PATH = "common.py";
const LIBRARY_URL = `path:/api/ee/transforms-python/library/${LIBRARY_PATH}`;
const SAVED_SOURCE = "x = 1\n";

type SetupOpts = {
  librarySource: string | null;
  canCreateLibraries?: boolean;
};

function setup({ librarySource, canCreateLibraries = true }: SetupOpts) {
  let syncType: RemoteSyncType = "read-write";
  let source = librarySource;

  setupPropertiesEndpoints(() =>
    createMockSettings({
      "git-sync-enabled": true,
      "git-sync-type": syncType,
    }),
  );
  setupRemoteSyncSettingsEndpoint(() => {
    syncType = "read-only";
    return createMockUpdateRemoteSyncSettingsResponse();
  });
  fetchMock.get(LIBRARY_URL, () => {
    if (source == null) {
      return { status: 404, body: "Not found." };
    }
    const library: PythonLibrary = {
      path: LIBRARY_PATH,
      source,
      can_write: syncType === "read-write",
    };
    return library;
  });
  fetchMock.put(LIBRARY_URL, () => {
    source = SAVED_SOURCE;
    const library: PythonLibrary = { path: LIBRARY_PATH, source };
    return library;
  });

  const { store } = renderWithProviders(
    <Route
      path="/data-studio/transforms/library/:path"
      element={<PythonLibraryEditorPage />}
    />,
    {
      withRouter: true,
      initialRoute: `/data-studio/transforms/library/${LIBRARY_PATH}`,
      storeInitialState: createMockState({
        currentUser: createMockUser({
          is_superuser: true,
          permissions: createMockUserPermissions({
            can_access_transforms: true,
            can_create_python_libraries: canCreateLibraries,
          }),
        }),
        settings: mockSettings({
          "git-sync-enabled": true,
          "git-sync-type": "read-write",
        }),
      }),
    },
  );
  act(() => {
    store.dispatch(refetchSiteSettings());
  });

  return { store };
}

async function typeAndSave(source: string) {
  const editor = await screen.findByTestId("python-editor");
  await userEvent.clear(editor);
  await userEvent.type(editor, source);
  await userEvent.click(screen.getByRole("button", { name: "Save" }));
}

function getSavedBodies(): unknown[] {
  return fetchMock.callHistory
    .calls(LIBRARY_URL, { method: "PUT" })
    .map((call): unknown => JSON.parse(String(call.options.body)));
}

describe("PythonLibraryEditorPage", () => {
  it("locks editor after admin switches synced content to read-only", async () => {
    const { store } = setup({ librarySource: "a = 1\n" });
    expect(await screen.findByTestId("python-editor")).toBeEnabled();

    await act(async () => {
      await store.dispatch(
        remoteSyncApi.endpoints.updateRemoteSyncSettings.initiate({
          "git-sync-type": "read-only",
        }),
      );
    });

    expect(await screen.findByRole("alert")).toHaveTextContent(
      /The Python library is not editable/,
    );
    await waitFor(() =>
      expect(screen.getByTestId("python-editor")).toBeDisabled(),
    );
  });

  it("hides Save and Revert after saving existing library", async () => {
    setup({ librarySource: "a = 1\n" });

    await typeAndSave(SAVED_SOURCE);

    await waitFor(() =>
      expect(getSavedBodies()).toEqual([{ source: SAVED_SOURCE }]),
    );
    await waitFor(() =>
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument(),
    );
    expect(
      screen.queryByRole("button", { name: "Revert" }),
    ).not.toBeInTheDocument();
    expect(screen.getByTestId("python-editor")).toHaveValue(SAVED_SOURCE);
  });

  it("locks editor of missing library for user who cannot create libraries", async () => {
    setup({ librarySource: null, canCreateLibraries: false });

    await waitFor(() =>
      expect(screen.getByTestId("python-editor")).toBeDisabled(),
    );
  });

  it("opens editor of missing library for user who can create libraries", async () => {
    setup({ librarySource: null });

    expect(await screen.findByTestId("python-editor")).toBeEnabled();
  });
});
