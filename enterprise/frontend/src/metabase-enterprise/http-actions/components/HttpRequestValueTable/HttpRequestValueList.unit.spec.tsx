import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { screen, waitFor, within } from "__support__/ui";
import type {
  HttpRequestSecret,
  HttpRequestVariable,
  HttpService,
} from "metabase-types/api";
import {
  createMockHttpRequestSecret,
  createMockHttpRequestVariable,
  createMockHttpService,
} from "metabase-types/api/mocks";

import {
  clickButton,
  setupServiceRoutes,
} from "../../pages/HttpActionPage/tests/setup";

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

type SetupOpts = {
  page?: "secrets" | "variables";
  service?: HttpService;
  secrets?: HttpRequestSecret[];
  variables?: HttpRequestVariable[];
};

/** Renders the tab of the page's kind of the service with id 1. */
function setup({
  page = "secrets",
  service = createMockHttpService({ id: 1 }),
  secrets = [CRM_API_TOKEN, SLACK_BOT_TOKEN],
  variables = [CRM_BASE_URL, ERP_URL],
}: SetupOpts = {}) {
  return setupServiceRoutes({
    initialRoute: `/data-studio/services/1/${page}`,
    services: [service],
    secrets,
    variables,
  });
}

const findRow = (name: string) =>
  screen.findByRole("row", { name: new RegExp(name) });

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
  describe.each(PAGES)("the $page page", (kind) => {
    it("opens a stored value's page from its row", async () => {
      const { router } = setup({ page: kind.page });

      await userEvent.click(await findRow(kind.stored.name));

      expect(router?.location.pathname).toBe(
        `/data-studio/services/1/${kind.page}/1`,
      );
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

      // names are unique ignoring case, so the backend refuses to create this one
      await userEvent.click(await findRow(name));
      expect(router?.location.pathname).toBe(
        `/data-studio/services/1/${kind.page}`,
      );
    });

    it("deletes a value from its menu, which offers only that, after a confirmation that lists the actions that use it", async () => {
      setup({ page: kind.page });

      await clickButton(
        await findRow(kind.stored.name),
        `${kind.stored.name} options`,
      );
      expect(screen.getAllByRole("menuitem")).toHaveLength(1);
      await userEvent.click(screen.getByRole("menuitem", { name: /Delete/ }));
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
    it("shows the default its service lists, as it lists it, for a variable that isn't set", async () => {
      setup({
        page: "variables",
        service: createMockHttpService({
          id: 1,
          variables: [{ name: "erp_url", default: "https://erp.acme.com" }],
        }),
        variables: [CRM_BASE_URL, ERP_URL, { name: "billing_url", set: false }],
      });

      expect(
        within(await findRow("erp_url")).getByText(
          "Default: https://erp.acme.com",
        ),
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
});
