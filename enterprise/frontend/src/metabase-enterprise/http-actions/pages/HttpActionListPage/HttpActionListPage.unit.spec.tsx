import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionProvidersEndpoint,
  setupHttpActionsEndpoints,
  setupListDataAppsEndpoint,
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
import { Route } from "metabase/router";
import type { DataApp, HttpAction } from "metabase-types/api";
import {
  createMockActionProvider,
  createMockDataApp,
  createMockHttpProviderAction,
  createMockHttpRequestAction,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { HttpActionListPage } from "./HttpActionListPage";

const REQUEST_DISCOUNT = createMockHttpRequestAction({
  id: 1,
  name: "requestDiscount",
  http_action: {
    request: { method: "POST", url: "https://crm.acme.com/discounts" },
  },
});

const FILE_BUG_REPORT = createMockHttpProviderAction({
  id: 2,
  name: "fileBugReport",
  status: {
    status: "needs-setup",
    reasons: ["The secret slack_bot_token isn't set."],
  },
});

const LOOKUP_DEAL = createMockHttpRequestAction({
  id: 3,
  name: "lookupDeal",
  http_action: {
    request: { method: "GET", url: "{{env.crm_url}}/deals/{{params.id}}" },
  },
});

const SALES_APP = createMockDataApp({
  id: 1,
  name: "Sales",
  allowed_actions: [REQUEST_DISCOUNT.entity_id, FILE_BUG_REPORT.entity_id],
});

const SUPPORT_APP = createMockDataApp({
  id: 2,
  slug: "support",
  name: "Support",
  allowed_actions: [REQUEST_DISCOUNT.entity_id],
});

type SetupOpts = {
  actions?: HttpAction[];
  apps?: DataApp[];
  isRemoteSyncReadOnly?: boolean;
};

function setup({
  actions = [REQUEST_DISCOUNT, FILE_BUG_REPORT, LOOKUP_DEAL],
  apps = [SALES_APP, SUPPORT_APP],
  isRemoteSyncReadOnly = false,
}: SetupOpts = {}) {
  setupHttpActionsEndpoints(actions);
  setupActionProvidersEndpoint([createMockActionProvider()]);
  setupListDataAppsEndpoint(apps);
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

  const { router } = renderWithProviders(
    <Route path="/" element={<HttpActionListPage />} />,
    { withRouter: true, storeInitialState: state },
  );

  return { router };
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

describe("HttpActionListPage", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 1000 });
  });

  afterEach(() => {
    reinitialize();
  });

  it("shows the name, type, request, apps and status of each action", async () => {
    setup();

    const requestRow = await findRow("requestDiscount");
    expect(
      screen
        .getAllByRole("columnheader")
        .map((header) => header.textContent)
        .filter(Boolean),
    ).toEqual(["Name", "Type", "Request", "Used by", "Status"]);
    expect(within(requestRow).getByText("HTTP request")).toBeInTheDocument();
    expect(
      within(requestRow).getByText("POST crm.acme.com"),
    ).toBeInTheDocument();
    expect(within(requestRow).getByText("2 apps")).toBeInTheDocument();
    expect(within(requestRow).getByText("OK")).toBeInTheDocument();

    const templateRow = await findRow("fileBugReport");
    expect(
      within(templateRow).getByText("Slack: Post a message"),
    ).toBeInTheDocument();
    expect(within(templateRow).getByText("Post a message")).toBeInTheDocument();
    expect(within(templateRow).getByText("1 app")).toBeInTheDocument();

    const envRow = await findRow("lookupDeal");
    expect(within(envRow).getByText("GET {{env.crm_url}}")).toBeInTheDocument();
    expect(within(envRow).getByText("0 apps")).toBeInTheDocument();
  });

  it("marks an action that uses a template", async () => {
    setup();

    expect(
      within(await findRow("fileBugReport")).getByText("Template"),
    ).toBeInTheDocument();
    expect(
      within(await findRow("requestDiscount")).queryByText("Template"),
    ).not.toBeInTheDocument();
  });

  it("shows the status from the action, with its reasons on hover", async () => {
    setup();

    const row = await findRow("fileBugReport");
    await userEvent.hover(within(row).getByText("Needs setup"));

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "The secret slack_bot_token isn't set.",
    );
  });

  it("links the tabs to actions, secrets and variables", async () => {
    setup();

    expect(await screen.findByRole("tab", { name: "Actions" })).toHaveAttribute(
      "href",
      "/data-studio/http-actions",
    );
    expect(screen.getByRole("tab", { name: "Secrets" })).toHaveAttribute(
      "href",
      "/data-studio/http-actions/secrets",
    );
    expect(screen.getByRole("tab", { name: "Variables" })).toHaveAttribute(
      "href",
      "/data-studio/http-actions/variables",
    );
  });

  it("offers a blank HTTP request and a template from the New menu", async () => {
    setup();

    await userEvent.click(await screen.findByRole("button", { name: /New/ }));

    expect(
      screen.getAllByRole("menuitem").map((item) => item.textContent),
    ).toEqual(["From scratch", "From template"]);
    expect(
      screen.getByRole("menuitem", { name: /From scratch/ }),
    ).toHaveAttribute("href", "/data-studio/http-actions/new");

    await userEvent.click(
      screen.getByRole("menuitem", { name: /From template/ }),
    );
    expect(
      await screen.findByRole("dialog", {
        name: "New HTTP action from a template",
      }),
    ).toBeInTheDocument();
  });

  it("links to the archived actions from the section menu", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: "HTTP action options" }),
    );

    expect(
      screen.getByRole("menuitem", { name: /View archived HTTP actions/ }),
    ).toHaveAttribute("href", "/data-studio/http-actions/archived");
  });

  it("opens an action's page from its row", async () => {
    const { router } = setup();

    await userEvent.click(await screen.findByText("requestDiscount"));

    expect(router?.location.pathname).toBe("/data-studio/http-actions/1");
  });

  it("archives an action after a confirmation that lists the apps that will stop opening", async () => {
    setup();

    const row = await findRow("requestDiscount");
    await userEvent.click(
      within(row).getByRole("button", { name: "requestDiscount options" }),
    );
    await userEvent.click(screen.getByRole("menuitem", { name: /Archive/ }));

    const dialog = await screen.findByRole("dialog");
    expect(
      within(dialog).getByText("These apps list it and will stop opening:"),
    ).toBeInTheDocument();
    expect(within(dialog).getByText("Sales")).toBeInTheDocument();
    expect(within(dialog).getByText("Support")).toBeInTheDocument();

    await userEvent.click(
      within(dialog).getByRole("button", { name: "Archive" }),
    );

    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    const calls = fetchMock.callHistory.calls("path:/api/action/1", {
      method: "PUT",
    });
    expect(calls.map((call) => JSON.parse(String(call.options.body)))).toEqual([
      { archived: true },
    ]);
  });

  it("keeps the confirmation open with the error when archiving fails", async () => {
    setup();
    fetchMock.modifyRoute("http-action-1-put", {
      response: { status: 400, body: { message: "The action is locked." } },
    });

    const row = await findRow("requestDiscount");
    await userEvent.click(
      within(row).getByRole("button", { name: "requestDiscount options" }),
    );
    await userEvent.click(screen.getByRole("menuitem", { name: /Archive/ }));
    const dialog = await screen.findByRole("dialog");
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Archive" }),
    );

    expect(
      await within(dialog).findByText("The action is locked."),
    ).toBeInTheDocument();
    expect(screen.getByRole("dialog")).toBeInTheDocument();
  });

  it("shows that git manages the actions under a read-only remote sync, and offers no writes", async () => {
    setup({ isRemoteSyncReadOnly: true });

    const row = await findRow("requestDiscount");

    expect(screen.getByText("Managed in git")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /New/ }),
    ).not.toBeInTheDocument();
    expect(
      within(row).queryByRole("button", { name: "requestDiscount options" }),
    ).not.toBeInTheDocument();
  });
});
