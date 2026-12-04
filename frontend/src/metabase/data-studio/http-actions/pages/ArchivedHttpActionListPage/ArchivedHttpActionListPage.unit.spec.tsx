import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionProvidersEndpoint,
  setupHttpActionsEndpoints,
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
import { PLUGIN_DATA_APPS, reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import {
  createMockActionProvider,
  createMockDataApp,
  createMockHttpRequestAction,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { ArchivedHttpActionListPage } from "./ArchivedHttpActionListPage";

const ARCHIVED_ACTION = createMockHttpRequestAction({
  id: 1,
  name: "requestDiscount",
  archived: true,
});

const LIVE_ACTION = createMockHttpRequestAction({
  id: 2,
  name: "lookupDeal",
});

const SALES_APP = createMockDataApp({
  id: 1,
  name: "Sales",
  allowed_actions: [ARCHIVED_ACTION.entity_id],
});

type SetupOpts = {
  isRemoteSyncReadOnly?: boolean;
};

function setup({ isRemoteSyncReadOnly = false }: SetupOpts = {}) {
  setupHttpActionsEndpoints([ARCHIVED_ACTION, LIVE_ACTION]);
  setupActionProvidersEndpoint([createMockActionProvider()]);
  PLUGIN_DATA_APPS.useDataApps = () => ({
    data: [SALES_APP],
    isLoading: false,
  });
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings({
      "remote-sync-enabled": isRemoteSyncReadOnly,
      "remote-sync-type": isRemoteSyncReadOnly ? "read-only" : undefined,
      "token-features": createMockTokenFeatures({
        remote_sync: isRemoteSyncReadOnly,
      }),
    }),
  });
  if (isRemoteSyncReadOnly) {
    setupEnterpriseOnlyPlugin("remote_sync");
  }

  renderWithProviders(
    <Route path="/" element={<ArchivedHttpActionListPage />} />,
    { withRouter: true, storeInitialState: state },
  );
}

async function openRowMenuItem(name: RegExp) {
  await userEvent.click(
    await screen.findByRole("button", { name: "requestDiscount options" }),
  );
  await userEvent.click(screen.getByRole("menuitem", { name }));
  return screen.findByRole("dialog");
}

describe("ArchivedHttpActionListPage", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 1000 });
  });

  afterEach(() => {
    reinitialize();
  });

  it("lists only archived actions", async () => {
    setup();

    expect(await screen.findByText("requestDiscount")).toBeInTheDocument();
    expect(screen.queryByText("lookupDeal")).not.toBeInTheDocument();
  });

  it("restores an action after a confirmation that lists the apps that list it", async () => {
    setup();

    const dialog = await openRowMenuItem(/Restore/);
    expect(
      within(dialog).getByText("These apps list it and can use it again:"),
    ).toBeInTheDocument();
    expect(within(dialog).getByText("Sales")).toBeInTheDocument();

    await userEvent.click(
      within(dialog).getByRole("button", { name: "Restore" }),
    );

    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    const calls = fetchMock.callHistory.calls("path:/api/action/1", {
      method: "PUT",
    });
    expect(calls.map((call) => JSON.parse(String(call.options.body)))).toEqual([
      { archived: false },
    ]);
  });

  it("deletes an action permanently after a confirmation that lists the apps that won't open", async () => {
    setup();

    const dialog = await openRowMenuItem(/Delete permanently/);
    expect(
      within(dialog).getByText(
        "These apps list it and won't open until it's removed from their allowed actions:",
      ),
    ).toBeInTheDocument();
    expect(within(dialog).getByText("Sales")).toBeInTheDocument();

    await userEvent.click(
      within(dialog).getByRole("button", { name: "Delete permanently" }),
    );

    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    expect(
      fetchMock.callHistory.calls("path:/api/action/1", { method: "DELETE" }),
    ).toHaveLength(1);
  });

  it("shows that git manages the actions under a read-only remote sync, and offers no writes", async () => {
    setup({ isRemoteSyncReadOnly: true });

    expect(await screen.findByText("requestDiscount")).toBeInTheDocument();
    expect(screen.getByText("Managed in git")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "requestDiscount options" }),
    ).not.toBeInTheDocument();
  });
});
