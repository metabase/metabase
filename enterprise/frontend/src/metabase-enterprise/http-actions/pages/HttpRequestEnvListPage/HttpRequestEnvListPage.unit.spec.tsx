import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateHttpRequestEnvEndpoint,
  setupDeleteHttpRequestEnvEndpoint,
  setupHttpRequestEnvsEndpoint,
  setupUpdateHttpRequestEnvEndpoint,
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
import { Route } from "metabase/router";
import type { HttpRequestEnv } from "metabase-types/api";
import {
  createMockHttpRequestEnv,
  createMockUser,
} from "metabase-types/api/mocks";

import { HttpRequestEnvListPage } from "./HttpRequestEnvListPage";

const CRM_BASE_URL = createMockHttpRequestEnv({
  id: 1,
  name: "crm_base_url",
  value: "https://crm.acme.com",
  used_by: [{ id: 3, name: "lookupDeal" }],
});

// the actions' template supplies a default, which applies while the variable isn't set
const SLACK_API_URL: HttpRequestEnv = {
  name: "slack_api_url",
  set: false,
  used_by: [
    { id: 2, name: "postUpdate", default: "https://slack.com/api" },
    { id: 6, name: "replyInThread", default: "https://slack.com/api" },
  ],
};

// an HTTP request that reads the variable itself has no default to fall back to
const SHARED_API_URL: HttpRequestEnv = {
  name: "shared_api_url",
  set: false,
  used_by: [
    { id: 7, name: "postDigest", default: "https://slack.com/api" },
    { id: 8, name: "lookupChannel" },
  ],
};

const ERP_URL: HttpRequestEnv = {
  name: "erp_url",
  set: false,
  used_by: [{ id: 5, name: "syncOrders" }],
};

type SetupOpts = {
  envs?: HttpRequestEnv[];
};

function setup({
  envs = [CRM_BASE_URL, SLACK_API_URL, SHARED_API_URL, ERP_URL],
}: SetupOpts = {}) {
  setupHttpRequestEnvsEndpoint(envs);
  setupUpdateHttpRequestEnvEndpoint(CRM_BASE_URL);
  setupDeleteHttpRequestEnvEndpoint(CRM_BASE_URL.id);
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings(),
  });

  renderWithProviders(<Route path="/" element={<HttpRequestEnvListPage />} />, {
    withRouter: true,
    storeInitialState: state,
  });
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

async function openRowMenuItem(name: string, item: RegExp) {
  const row = await findRow(name);
  await userEvent.click(
    within(row).getByRole("button", { name: `${name} options` }),
  );
  await userEvent.click(screen.getByRole("menuitem", { name: item }));
}

async function getLastRequestBody(name: string) {
  await waitFor(() => expect(fetchMock.callHistory.called(name)).toBe(true));
  const body: unknown = await fetchMock.callHistory
    .lastCall(name)
    ?.request?.json();
  return body;
}

describe("HttpRequestEnvListPage", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 1000 });
  });

  it("shows each variable's value, how to use it and the actions that use it", async () => {
    setup();

    const row = await findRow("crm_base_url");
    expect(
      screen
        .getAllByRole("columnheader")
        .map((header) => header.textContent)
        .filter(Boolean),
    ).toEqual(["Name", "Value", "Status", "Used by"]);
    expect(within(row).getByText("https://crm.acme.com")).toBeInTheDocument();
    expect(
      within(row).getByText("Use it as {{env.crm_base_url}}"),
    ).toBeInTheDocument();
    expect(within(row).getByText("1 action")).toBeInTheDocument();
  });

  it("links to each action that uses a variable on hovering its action count", async () => {
    setup();

    const row = await findRow("crm_base_url");
    await userEvent.hover(within(row).getByText("1 action"));

    const list = await screen.findByRole("list", { name: "Used by" });
    expect(
      within(list).getByRole("link", { name: "lookupDeal" }),
    ).toHaveAttribute("href", "/data-studio/http-actions/3");
  });

  it("lists a name that actions use and this instance hasn't set as Not set, with Set value", async () => {
    setupCreateHttpRequestEnvEndpoint(
      createMockHttpRequestEnv({ id: 2, name: "erp_url" }),
    );
    setup();

    const row = await findRow("erp_url");
    expect(within(row).getByText("Not set")).toBeInTheDocument();

    await userEvent.click(
      within(row).getByRole("button", { name: "Set value" }),
    );
    const dialog = await screen.findByRole("dialog", {
      name: "Create variable",
    });
    expect(within(dialog).getByLabelText("Name")).toHaveValue("erp_url");
    await userEvent.type(
      within(dialog).getByLabelText("Value"),
      "https://erp.acme.com",
    );
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Create" }),
    );

    expect(await getLastRequestBody("http-request-env-post")).toEqual({
      name: "erp_url",
      value: "https://erp.acme.com",
    });
  });

  it("shows the default that every action using a variable that isn't set falls back to, and still offers Set value", async () => {
    setup();

    const row = await findRow("slack_api_url");
    expect(within(row).getByText("Default: slack.com/api")).toBeInTheDocument();
    expect(within(row).queryByText("Not set")).not.toBeInTheDocument();
    expect(
      within(row).getByRole("button", { name: "Set value" }),
    ).toBeInTheDocument();
  });

  it("shows whether each variable is set, falls back to a default or isn't set", async () => {
    setup();

    expect(
      within(await findRow("crm_base_url")).getByText("Set"),
    ).toBeInTheDocument();
    expect(
      within(await findRow("slack_api_url")).getByText("Default in use"),
    ).toBeInTheDocument();
    expect(
      within(await findRow("erp_url")).getAllByText("Not set"),
    ).toHaveLength(1);
  });

  it("says Not set when an action that uses the variable has no default to fall back to", async () => {
    setup();

    const row = await findRow("shared_api_url");
    expect(within(row).getByText("Not set")).toBeInTheDocument();
    expect(within(row).queryByText(/Default/)).not.toBeInTheDocument();
  });

  it("hints that names are matched exactly when a set variable's name differs only in case", async () => {
    setup({
      envs: [
        CRM_BASE_URL,
        {
          name: "CRM_BASE_URL",
          set: false,
          used_by: [{ id: 4, name: "syncDeals" }],
        },
      ],
    });

    const row = await findRow("CRM_BASE_URL");
    expect(
      within(row).getByText(
        "A variable named crm_base_url is set, but names must match exactly, case included. Rename that variable to CRM_BASE_URL, or change the actions that use CRM_BASE_URL to use crm_base_url.",
      ),
    ).toBeInTheDocument();
  });

  it("edits a variable's value", async () => {
    setup();

    await openRowMenuItem("crm_base_url", /Edit/);
    const dialog = await screen.findByRole("dialog", { name: "Edit variable" });
    const value = within(dialog).getByLabelText("Value");
    expect(value).toHaveValue("https://crm.acme.com");
    await userEvent.clear(value);
    await userEvent.type(value, "https://crm.example.com");
    await userEvent.click(within(dialog).getByRole("button", { name: "Save" }));

    expect(await getLastRequestBody("http-request-env-1-put")).toEqual({
      name: "crm_base_url",
      value: "https://crm.example.com",
    });
  });

  it("deletes a variable after a confirmation that lists the actions that use it", async () => {
    setup();

    await openRowMenuItem("crm_base_url", /Delete/);
    const dialog = await screen.findByRole("dialog", {
      name: "Delete crm_base_url?",
    });
    expect(
      within(dialog).getByText(
        "These actions use it and will see it as not set:",
      ),
    ).toBeInTheDocument();
    expect(within(dialog).getByText("lookupDeal")).toBeInTheDocument();

    await userEvent.click(
      within(dialog).getByRole("button", { name: "Delete" }),
    );

    await waitFor(() =>
      expect(fetchMock.callHistory.called("http-request-env-1-delete")).toBe(
        true,
      ),
    );
  });
});
