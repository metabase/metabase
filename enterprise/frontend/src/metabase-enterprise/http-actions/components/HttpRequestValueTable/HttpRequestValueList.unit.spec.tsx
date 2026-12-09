import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupHttpRequestItemsEndpoints,
  setupHttpServicesEndpoints,
} from "__support__/server-mocks";
import { mockRemoteSyncSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Outlet, Route } from "metabase/router";
import type {
  HttpRequestSecret,
  HttpRequestVariable,
  HttpService,
} from "metabase-types/api";
import {
  createMockHttpRequestSecret,
  createMockHttpRequestVariable,
  createMockHttpService,
  createMockUser,
} from "metabase-types/api/mocks";

import { clickButton } from "../../pages/HttpActionPage/tests/setup";
import { getServiceRoutes } from "../../routes";

const CRM_API_TOKEN = createMockHttpRequestSecret({
  id: 1,
  name: "crm_api_token",
  allowed_hosts: ["https://crm.acme.com"],
  actions: [
    { id: 1, name: "requestDiscount" },
    { id: 3, name: "lookupDeal" },
  ],
});

const SLACK_BOT_TOKEN: HttpRequestSecret = {
  name: "slack_bot_token",
  set: false,
};

const CRM_BASE_URL = createMockHttpRequestVariable({
  id: 1,
  name: "crm_base_url",
  value: "https://crm.acme.com",
  actions: [{ id: 3, name: "lookupDeal" }],
});

const ERP_URL: HttpRequestVariable = {
  name: "erp_url",
  set: false,
};

const CRM_SERVICE = createMockHttpService({ id: 1 });

type SetupOpts = {
  page?: "secrets" | "variables";
  service?: HttpService;
  secrets?: HttpRequestSecret[];
  variables?: HttpRequestVariable[];
  isRemoteSyncReadOnly?: boolean;
};

/** Renders the services routes at the tab of the page's kind of the service with id 1, for an admin. */
function setup({
  page = "secrets",
  service = CRM_SERVICE,
  secrets = [CRM_API_TOKEN, SLACK_BOT_TOKEN],
  variables = [CRM_BASE_URL, ERP_URL],
  isRemoteSyncReadOnly = false,
}: SetupOpts = {}) {
  const settings = mockRemoteSyncSettings(isRemoteSyncReadOnly);
  setupHttpServicesEndpoints([service]);
  setupHttpRequestItemsEndpoints(1, "secret", secrets);
  setupHttpRequestItemsEndpoints(1, "variable", variables);
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings,
  });

  return renderWithProviders(
    <Route path="/data-studio/services">{getServiceRoutes(Outlet)}</Route>,
    {
      withRouter: true,
      initialRoute: `/data-studio/services/1/${page}`,
      storeInitialState: state,
    },
  );
}

const findRow = (name: string) =>
  screen.findByRole("row", { name: new RegExp(name) });

async function openRowMenuItem(name: string, item: RegExp) {
  await clickButton(await findRow(name), `${name} options`);
  await userEvent.click(screen.getByRole("menuitem", { name: item }));
}

const UNSET_ADMIN_TOKEN = createMockHttpRequestSecret({
  id: 2,
  name: "admin_token",
  allowed_hosts: [],
  set: false,
});

const UNSET_BILLING_URL = createMockHttpRequestVariable({
  id: 2,
  name: "billing_url",
  value: null,
  set: false,
});

const PAGES = [
  {
    page: "secrets",
    storedUnset: UNSET_ADMIN_TOKEN,
    stored: CRM_API_TOKEN,
    usedBy: ["requestDiscount", "lookupDeal"],
    unset: SLACK_BOT_TOKEN,
    deleteRoute: "http-request-secret-1-delete",
  },
  {
    page: "variables",
    storedUnset: UNSET_BILLING_URL,
    stored: CRM_BASE_URL,
    usedBy: ["lookupDeal"],
    unset: ERP_URL,
    deleteRoute: "http-request-variable-1-delete",
  },
] as const;

describe("HttpRequestValueList", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 1000 });
  });

  afterEach(() => {
    reinitialize();
  });

  describe.each(PAGES)("the $page page", (kind) => {
    it("opens a stored value's page from its row", async () => {
      const { router } = setup({ page: kind.page });

      await userEvent.click(await findRow(kind.stored.name));

      expect(router?.location.pathname).toBe(
        `/data-studio/services/1/${kind.page}/1`,
      );
      expect(await screen.findByLabelText("Name")).toHaveValue(
        kind.stored.name,
      );
    });

    it("offers only Delete in a stored value's menu", async () => {
      setup({ page: kind.page });

      await clickButton(
        await findRow(kind.stored.name),
        `${kind.stored.name} options`,
      );

      expect(screen.getAllByRole("menuitem")).toHaveLength(1);
      expect(
        screen.getByRole("menuitem", { name: /Delete/ }),
      ).toBeInTheDocument();
    });

    it("lists the values of its service only", async () => {
      setup({ page: kind.page });

      await findRow(kind.stored.name);
      expect(
        fetchMock.callHistory.called(
          `path:/api/ee/http-service/1/${kind.page === "secrets" ? "secret" : "variable"}`,
        ),
      ).toBe(true);
    });

    it("opens the page that sets a name that the service uses and this instance hasn't set from its row, which has no menu", async () => {
      const { router } = setup({ page: kind.page });

      const row = await findRow(kind.unset.name);
      expect(
        within(row).queryByRole("button", {
          name: `${kind.unset.name} options`,
        }),
      ).not.toBeInTheDocument();
      await userEvent.click(row);

      expect(`${router?.location.pathname}${router?.location.search}`).toBe(
        `/data-studio/services/1/${kind.page}/new?name=${kind.unset.name}`,
      );
      expect(await screen.findByLabelText("Name")).toHaveValue(kind.unset.name);
    });

    it("opens the page of a stored value that isn't set from its row, which says so and has no menu", async () => {
      const { router } = setup({
        page: kind.page,
        secrets: [CRM_API_TOKEN, UNSET_ADMIN_TOKEN],
        variables: [CRM_BASE_URL, UNSET_BILLING_URL],
      });

      const row = await findRow(kind.storedUnset.name);
      expect(within(row).getByText("Not set")).toBeInTheDocument();
      expect(
        within(row).queryByRole("button", {
          name: `${kind.storedUnset.name} options`,
        }),
      ).not.toBeInTheDocument();
      await userEvent.click(row);

      expect(router?.location.pathname).toBe(
        `/data-studio/services/1/${kind.page}/2`,
      );
      expect(await screen.findByLabelText("Name")).toHaveValue(
        kind.storedUnset.name,
      );
    });

    it("opens the page that creates a value from New", async () => {
      const { router } = setup({ page: kind.page });

      await userEvent.click(await screen.findByRole("link", { name: /New/ }));

      expect(router?.location.pathname).toBe(
        `/data-studio/services/1/${kind.page}/new`,
      );
      expect(await screen.findByLabelText("Name")).toHaveValue("");
    });

    it("offers no page for a name that differs only in case from a set one", async () => {
      const name = kind.stored.name.toUpperCase();
      const { router } = setup({
        page: kind.page,
        secrets: [CRM_API_TOKEN, { name, set: false }],
        variables: [CRM_BASE_URL, { name, set: false }],
      });

      const row = await findRow(name);
      // names are unique ignoring case, so the backend refuses to create this one
      expect(
        within(row).queryByRole("button", { name: `${name} options` }),
      ).not.toBeInTheDocument();
      await userEvent.click(row);
      expect(router?.location.pathname).toBe(
        `/data-studio/services/1/${kind.page}`,
      );
    });

    it("doesn't query the dependency graph for its rows", async () => {
      setup({ page: kind.page });

      await findRow(kind.stored.name);
      expect(
        fetchMock.callHistory.called(
          "path:/api/ee/dependencies/graph/dependents",
        ),
      ).toBe(false);
    });

    it("deletes a value after a confirmation that lists the actions that use it", async () => {
      setup({ page: kind.page });

      await openRowMenuItem(kind.stored.name, /Delete/);
      const dialog = await screen.findByRole("dialog", {
        name: `Delete ${kind.stored.name}?`,
      });
      for (const name of kind.usedBy) {
        expect(await within(dialog).findByText(name)).toBeInTheDocument();
      }

      await clickButton(dialog, "Delete");

      await waitFor(() =>
        expect(fetchMock.callHistory.called(kind.deleteRoute)).toBe(true),
      );
    });
  });

  describe("variables", () => {
    it("shows the default its service lists for a variable that isn't set", async () => {
      setup({
        page: "variables",
        service: createMockHttpService({
          id: 1,
          variables: [{ name: "erp_url", default: "https://erp.acme.com" }],
        }),
        variables: [CRM_BASE_URL, ERP_URL, { name: "billing_url", set: false }],
      });

      expect(
        within(await findRow("erp_url")).getByText("Default: erp.acme.com"),
      ).toBeInTheDocument();
      expect(
        within(await findRow("erp_url")).getByText("Default in use"),
      ).toBeInTheDocument();
      expect(
        within(await findRow("crm_base_url")).getByText("Set"),
      ).toBeInTheDocument();
      expect(
        within(await findRow("billing_url")).getByText("Not set"),
      ).toBeInTheDocument();
    });
  });

  describe("secrets", () => {
    it("keeps secrets editable under a read-only remote sync, since this instance sets them", async () => {
      setup({ isRemoteSyncReadOnly: true });

      const row = await findRow("crm_api_token");
      expect(screen.getByRole("link", { name: /New$/ })).toBeInTheDocument();
      expect(
        within(row).getByRole("button", { name: "crm_api_token options" }),
      ).toBeEnabled();
    });
  });
});
