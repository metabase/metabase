import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionProvidersEndpoint,
  setupCollectionItemsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import { httpActionApi, useListDataAppsQuery } from "metabase-enterprise/api";
import type { BaseEntityId, DataApp, HttpAction } from "metabase-types/api";
import {
  createMockActionProvider,
  createMockCollectionItem,
  createMockDataApp,
  createMockHttpProviderAction,
  createMockHttpRequestAction,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";
import { createMockEntityId } from "metabase-types/api/mocks/entity-id";

import { DataAppActionsPage } from "./DataAppActionsPage";

const SALES_APP = createMockDataApp({
  slug: "sales",
  name: "Sales",
  resource_collection_id: 7,
});

const ADD_DEAL = createMockCollectionItem({
  id: 21,
  model: "action",
  name: "addDeal",
});

const REQUEST_DISCOUNT = createMockHttpRequestAction({
  id: 1,
  name: "requestDiscount",
});

const POST_UPDATE = createMockHttpProviderAction({
  id: 2,
  name: "postUpdate",
  status: {
    status: "needs-setup",
    reasons: ["These secrets aren't set: slack_bot_token."],
  },
});

const LOOKUP_DEAL = createMockHttpRequestAction({
  id: 3,
  name: "lookupDeal",
});

const OLD_WEBHOOK = createMockHttpRequestAction({
  id: 4,
  name: "oldWebhook",
  archived: true,
});

const MISSING_ID = createMockEntityId("gOnEaCtIoNeNtItYiDxx1");

const HTTP_ACTIONS = [REQUEST_DISCOUNT, POST_UPDATE, LOOKUP_DEAL, OLD_WEBHOOK];

const isEntityIdList = (value: unknown): value is BaseEntityId[] =>
  Array.isArray(value) && value.every((id) => typeof id === "string");

const isBoolean = (value: unknown): value is boolean =>
  typeof value === "boolean";

function readBodyField<Value>(
  body: unknown,
  key: string,
  isValue: (value: unknown) => value is Value,
): Value {
  const request: unknown = typeof body === "string" ? JSON.parse(body) : null;
  const value: unknown =
    typeof request === "object" && request !== null
      ? Reflect.get(request, key)
      : undefined;
  if (isValue(value)) {
    return value;
  }
  throw new Error(`expected a valid ${key}`);
}

const readEntityIds = (body: unknown) =>
  readBodyField(body, "entity_ids", isEntityIdList);

// a test that fails while it holds a request must not leave it pending for the next one
let releaseHeldRequests: (() => void)[] = [];

type DataAppActionsServerOpts = {
  allowedActions: BaseEntityId[];
  /** What the app reports as missing, when it disagrees with the actions. */
  reportedMissingActions?: BaseEntityId[];
  /** A list read that answers with a server error. */
  failingRequest?: "http-actions" | "action-providers";
};

const SERVER_ERROR = { status: 500, body: { message: "Server error" } };

/**
 * Keeps the app's allowed actions and the HTTP actions on a fake server, which
 * reports as missing the listed ids that name no live HTTP action, as the
 * backend does. Its saves and its reads of the app can be held, to check what
 * the page sends meanwhile.
 */
function setupDataAppActionsServer({
  allowedActions,
  reportedMissingActions,
  failingRequest,
}: DataAppActionsServerOpts) {
  let allowed = allowedActions;
  let actions: HttpAction[] = HTTP_ACTIONS;
  let heldSave: Promise<void> | undefined;
  let heldAppRead: Promise<void> | undefined;

  const isLive = (entityId: BaseEntityId) =>
    actions.some((action) => action.entity_id === entityId && !action.archived);
  const getApp = (): DataApp => ({
    ...SALES_APP,
    allowed_actions: allowed,
    missing_actions:
      reportedMissingActions ??
      allowed.filter((entityId) => !isLive(entityId)).sort(),
  });
  const hold = () => {
    const held = defer<void>();
    const release = () => held.resolve();
    releaseHeldRequests.push(release);
    return { promise: held.promise, release };
  };

  fetchMock.get("path:/api/ee/apps", () => [getApp()]);
  fetchMock.get(`path:/api/ee/apps/${SALES_APP.slug}`, async () => {
    await heldAppRead;
    return getApp();
  });
  fetchMock.put(
    `path:/api/ee/apps/${SALES_APP.slug}/allowed-actions`,
    async (call) => {
      await heldSave;
      allowed = readEntityIds(call.options.body);
      return getApp();
    },
  );
  fetchMock.get("path:/api/action", ({ url }) => {
    if (failingRequest === "http-actions") {
      return SERVER_ERROR;
    }
    const params = new URL(url).searchParams;
    const archived = params.get("archived") === "true";
    return actions.filter(
      (action) =>
        action.type === params.get("type") && action.archived === archived,
    );
  });
  fetchMock.put("express:/api/action/:id", (call) => {
    const id = Number(call.expressParams?.id);
    const archived = readBodyField(call.options.body, "archived", isBoolean);
    actions = actions.map((action) =>
      action.id === id ? { ...action, archived } : action,
    );
    return actions.find((action) => action.id === id);
  });
  if (failingRequest === "action-providers") {
    fetchMock.get("path:/api/action/template", SERVER_ERROR);
  } else {
    setupActionProvidersEndpoint([createMockActionProvider()]);
  }
  setupCollectionItemsEndpoint({
    collection: { id: SALES_APP.resource_collection_id },
    collectionItems: [ADD_DEAL],
  });

  return {
    holdSaves: () => {
      const { promise, release } = hold();
      heldSave = promise;
      return release;
    },
    holdAppReads: () => {
      const { promise, release } = hold();
      heldAppRead = promise;
      return release;
    },
  };
}

function AppListProbe() {
  const { data: apps = [] } = useListDataAppsQuery();
  return (
    <div data-testid="app-list">
      {apps
        .map((app) => `${app.slug}: ${app.allowed_actions.length}`)
        .join(", ")}
    </div>
  );
}

type SetupOpts = Partial<DataAppActionsServerOpts> & {
  isRemoteSyncReadOnly?: boolean;
  withAppList?: boolean;
};

function setup({
  allowedActions = [REQUEST_DISCOUNT.entity_id, POST_UPDATE.entity_id],
  reportedMissingActions,
  failingRequest,
  isRemoteSyncReadOnly = false,
  withAppList = false,
}: SetupOpts = {}) {
  const server = setupDataAppActionsServer({
    allowedActions,
    reportedMissingActions,
    failingRequest,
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

  const view = renderWithProviders(
    <>
      <Route
        path="/data-studio/apps/:slug/actions"
        element={
          <>
            <DataAppActionsPage />
            {withAppList && <AppListProbe />}
          </>
        }
      />
      {/* The pages the rows open. */}
      <Route path="*" element={null} />
    </>,
    {
      withRouter: true,
      initialRoute: `/data-studio/apps/${SALES_APP.slug}/actions`,
      storeInitialState: state,
    },
  );

  return { ...view, ...server };
}

async function findRow(name: string) {
  await screen.findByText(name);
  const row = screen
    .getAllByRole("row")
    .find((row) => within(row).queryByText(name) !== null);
  if (row === undefined) {
    throw new Error(`No row for ${name}`);
  }
  return row;
}

async function findRemoveItem(name: string) {
  await userEvent.click(
    await screen.findByRole("button", { name: `${name} options` }),
  );
  return screen.findByRole("menuitem", {
    name: /Remove from allowed actions/,
  });
}

async function removeRow(name: string) {
  await userEvent.click(await findRemoveItem(name));
}

function getAppReads() {
  return fetchMock.callHistory.calls(`path:/api/ee/apps/${SALES_APP.slug}`, {
    method: "GET",
  });
}

function getAllowedActionRequests() {
  return fetchMock.callHistory
    .calls(`path:/api/ee/apps/${SALES_APP.slug}/allowed-actions`, {
      method: "PUT",
    })
    .map((call) => readEntityIds(call.options.body));
}

describe("DataAppActionsPage", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 1000 });
  });

  afterEach(() => {
    releaseHeldRequests.forEach((release) => release());
    releaseHeldRequests = [];
    reinitialize();
  });

  it("lists the app's data actions and its allowed HTTP actions, each with its type", async () => {
    setup();

    expect(
      within(await findRow("addDeal")).getByText("Data action"),
    ).toBeInTheDocument();
    const requestRow = await findRow("requestDiscount");
    expect(within(requestRow).getByText("HTTP request")).toBeInTheDocument();
    expect(within(requestRow).getByText("OK")).toBeInTheDocument();
    const updateRow = await findRow("postUpdate");
    expect(
      within(updateRow).getByText("Slack: Post a message"),
    ).toBeInTheDocument();
    expect(within(updateRow).getByText("Needs setup")).toBeInTheDocument();
    expect(screen.getByRole("columnheader", { name: "Type" })).toBeVisible();
    expect(screen.queryByText("lookupDeal")).not.toBeInTheDocument();
  });

  it.each(["http-actions", "action-providers"] as const)(
    "still lists the app's data actions when the %s request fails",
    async (failingRequest) => {
      setup({ failingRequest });

      expect(await findRow("addDeal")).toBeInTheDocument();
      // the list sends every request before it shows a row, so the failed one has settled after this
      await act(() => fetchMock.callHistory.flush(true));
      expect(
        within(await findRow("addDeal")).getByText("Data action"),
      ).toBeInTheDocument();
    },
  );

  it("says when the HTTP actions can't be read, lists none of them as missing, and offers none to allow", async () => {
    setup({ failingRequest: "http-actions" });

    expect(
      await screen.findByText(
        "The HTTP actions couldn't be loaded, so the app's allowed ones aren't listed.",
      ),
    ).toBeInTheDocument();
    expect(await findRow("addDeal")).toBeInTheDocument();
    expect(screen.queryByText(/Missing action/)).not.toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: /Allow HTTP action/ }),
    ).toBeDisabled();
  });

  it("lists a template action by its template's id when the templates can't be read", async () => {
    setup({ failingRequest: "action-providers" });

    expect(
      within(await findRow("postUpdate")).getByText("slack/post_message"),
    ).toBeInTheDocument();
    expect(await findRow("requestDiscount")).toBeInTheDocument();
  });

  it("opens an HTTP action's page from its row, and an app action's page from its own", async () => {
    const { router } = setup();

    await userEvent.click(await screen.findByText("requestDiscount"));
    expect(router?.location.pathname).toBe("/data-studio/http-actions/1");

    act(() => {
      router?.navigate(`/data-studio/apps/${SALES_APP.slug}/actions`);
    });
    await userEvent.click(await screen.findByText("addDeal"));
    expect(router?.location.pathname).toBe(
      `/data-studio/apps/${SALES_APP.slug}/actions/21`,
    );
  });

  it("offers only the live HTTP actions that aren't on the list, and allows the one picked", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: /Allow HTTP action/ }),
    );
    const dialog = await screen.findByRole("dialog");
    await userEvent.click(within(dialog).getByLabelText("HTTP action"));
    const options = await screen.findAllByRole("option");
    expect(options.map((option) => option.textContent)).toEqual(["lookupDeal"]);

    await userEvent.click(options[0]);
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Allow" }),
    );

    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    expect(getAllowedActionRequests()).toEqual([
      [
        REQUEST_DISCOUNT.entity_id,
        POST_UPDATE.entity_id,
        LOOKUP_DEAL.entity_id,
      ],
    ]);
    expect(await findRow("lookupDeal")).toBeInTheDocument();
  });

  it.each([
    { appReport: "reports it", reportedMissingActions: undefined },
    { appReport: "doesn't report it yet", reportedMissingActions: [] },
  ])(
    "shows a listed id that names no live HTTP action as a broken row when the app $appReport, and removes it from the list",
    async ({ reportedMissingActions }) => {
      setup({
        allowedActions: [REQUEST_DISCOUNT.entity_id, MISSING_ID],
        reportedMissingActions,
      });

      const missingName = `Missing action ${MISSING_ID}`;
      const missingRow = await findRow(missingName);
      expect(within(missingRow).getByText("-")).toBeInTheDocument();

      await removeRow(missingName);

      await waitFor(() =>
        expect(screen.queryByText(missingName)).not.toBeInTheDocument(),
      );
      expect(getAllowedActionRequests()).toEqual([
        [REQUEST_DISCOUNT.entity_id],
      ]);
      expect(screen.getByText("requestDiscount")).toBeInTheDocument();
    },
  );

  it("offers no other change to the list while one is being saved", async () => {
    const { holdSaves } = setup();
    expect(await findRow("postUpdate")).toBeInTheDocument();
    const releaseSave = holdSaves();

    await removeRow("postUpdate");
    await waitFor(() => expect(getAllowedActionRequests()).toHaveLength(1));

    expect(await findRemoveItem("requestDiscount")).toBeDisabled();
    expect(
      screen.getByRole("button", { name: /Allow HTTP action/ }),
    ).toBeDisabled();

    releaseSave();

    await waitFor(() =>
      expect(
        screen.getByRole("button", { name: /Allow HTTP action/ }),
      ).toBeEnabled(),
    );
    expect(getAllowedActionRequests()).toEqual([[REQUEST_DISCOUNT.entity_id]]);
  });

  it("waits for the app to be read again before a second removal, so that it builds on the first", async () => {
    const { holdAppReads } = setup();
    expect(await findRow("postUpdate")).toBeInTheDocument();
    const releaseAppReads = holdAppReads();

    await removeRow("postUpdate");
    await waitFor(() => expect(getAppReads()).toHaveLength(2));
    expect(await findRemoveItem("requestDiscount")).toBeDisabled();
    await userEvent.keyboard("{Escape}");

    releaseAppReads();
    await waitFor(() =>
      expect(screen.queryByText("postUpdate")).not.toBeInTheDocument(),
    );
    await removeRow("requestDiscount");

    await waitFor(() => expect(getAllowedActionRequests()).toHaveLength(2));
    expect(getAllowedActionRequests()).toEqual([
      [REQUEST_DISCOUNT.entity_id],
      [],
    ]);
  });

  it("waits for the app to be read again before allowing an action, so that it builds on a removal", async () => {
    const { holdAppReads } = setup();
    expect(await findRow("postUpdate")).toBeInTheDocument();
    const releaseAppReads = holdAppReads();

    await removeRow("postUpdate");
    await waitFor(() => expect(getAppReads()).toHaveLength(2));
    expect(
      screen.getByRole("button", { name: /Allow HTTP action/ }),
    ).toBeDisabled();

    releaseAppReads();
    await waitFor(() =>
      expect(
        screen.getByRole("button", { name: /Allow HTTP action/ }),
      ).toBeEnabled(),
    );
    await userEvent.click(
      screen.getByRole("button", { name: /Allow HTTP action/ }),
    );
    const dialog = await screen.findByRole("dialog");
    await userEvent.click(within(dialog).getByLabelText("HTTP action"));
    await userEvent.click(
      await screen.findByRole("option", { name: "lookupDeal" }),
    );
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Allow" }),
    );

    await waitFor(() => expect(getAllowedActionRequests()).toHaveLength(2));
    expect(getAllowedActionRequests()).toEqual([
      [REQUEST_DISCOUNT.entity_id],
      [REQUEST_DISCOUNT.entity_id, LOOKUP_DEAL.entity_id],
    ]);
  });

  it("marks an HTTP action that's archived elsewhere as missing", async () => {
    const { store } = setup();
    expect(await findRow("requestDiscount")).toBeInTheDocument();

    await act(async () => {
      await store.dispatch(
        httpActionApi.endpoints.updateHttpAction.initiate({
          id: REQUEST_DISCOUNT.id,
          archived: true,
        }),
      );
    });

    expect(
      await findRow(`Missing action ${REQUEST_DISCOUNT.entity_id}`),
    ).toBeInTheDocument();
    expect(screen.queryByText("requestDiscount")).not.toBeInTheDocument();
  });

  it("refreshes the data app list after a change, so the apps that use an action stay current", async () => {
    setup({ withAppList: true });
    await waitFor(() =>
      expect(screen.getByTestId("app-list")).toHaveTextContent("sales: 2"),
    );

    await removeRow("postUpdate");

    await waitFor(() =>
      expect(screen.getByTestId("app-list")).toHaveTextContent("sales: 1"),
    );
  });

  it("offers no changes to the list under a read-only remote sync", async () => {
    setup({
      allowedActions: [REQUEST_DISCOUNT.entity_id, MISSING_ID],
      isRemoteSyncReadOnly: true,
    });

    const missingName = `Missing action ${MISSING_ID}`;
    expect(await findRow(missingName)).toBeInTheDocument();
    expect(screen.getByText("requestDiscount")).toBeInTheDocument();
    expect(screen.getByText("Managed in git")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Allow HTTP action/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: `${missingName} options` }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "requestDiscount options" }),
    ).not.toBeInTheDocument();
  });
});
