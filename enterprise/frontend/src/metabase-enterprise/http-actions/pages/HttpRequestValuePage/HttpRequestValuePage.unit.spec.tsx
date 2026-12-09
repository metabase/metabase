import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  getRouteRequestBodies,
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
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { getServiceRoutes } from "../../routes";
import {
  clickButton,
  setupDependencyGraphStub,
} from "../HttpActionPage/tests/setup";

const CRM_API_TOKEN = createMockHttpRequestSecret({
  id: 1,
  name: "crm_api_token",
  allowed_hosts: ["https://crm.acme.com"],
  actions: [{ id: 3, name: "lookupDeal" }],
});

const CRM_BASE_URL = createMockHttpRequestVariable({
  id: 1,
  name: "crm_base_url",
  value: "https://crm.acme.com",
  actions: [{ id: 3, name: "lookupDeal" }],
});

const SECRET_VALUE = "s3cr3t-value";

const CRM_SERVICE = createMockHttpService({
  id: 1,
  secrets: [{ name: "slack_bot_token", allowed_hosts: ["https://slack.com"] }],
});

type SetupOpts = {
  initialRoute: string;
  service?: HttpService;
  secrets?: HttpRequestSecret[];
  variables?: HttpRequestVariable[];
  hasDependencies?: boolean;
  isRemoteSyncReadOnly?: boolean;
};

/** Renders the services routes at `initialRoute`, under the service with id 1, for an admin. */
function setup({
  initialRoute,
  service = CRM_SERVICE,
  secrets = [CRM_API_TOKEN],
  variables = [CRM_BASE_URL],
  hasDependencies = true,
  isRemoteSyncReadOnly = false,
}: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 1000 });
  const settings = mockRemoteSyncSettings(isRemoteSyncReadOnly, {
    "token-features": createMockTokenFeatures({
      dependencies: hasDependencies,
    }),
  });
  setupHttpServicesEndpoints([service]);
  setupHttpRequestItemsEndpoints(1, "secret", secrets);
  setupHttpRequestItemsEndpoints(1, "variable", variables);
  if (hasDependencies) {
    setupDependencyGraphStub();
  }
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings,
  });

  return renderWithProviders(
    <Route path="/data-studio/services">{getServiceRoutes(Outlet)}</Route>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: state,
    },
  );
}

const getHeader = () => screen.getByTestId("http-request-value-header");

const getTabNames = () =>
  within(getHeader())
    .getAllByRole("tab")
    .map((tab) => tab.textContent);

async function save() {
  await waitFor(() =>
    expect(
      within(getHeader()).getByRole("button", { name: "Save" }),
    ).toBeEnabled(),
  );
  await clickButton(getHeader(), "Save");
}

async function getLastRequestBody(name: string) {
  await waitFor(() => expect(fetchMock.callHistory.called(name)).toBe(true));
  return getRouteRequestBodies(name).at(-1);
}

async function replaceText(element: HTMLElement, text: string) {
  await userEvent.clear(element);
  await userEvent.type(element, text);
}

const KINDS = [
  {
    kind: "secret",
    listUrl: "/data-studio/services/1/secrets",
    stored: CRM_API_TOKEN,
    newName: "slack_bot_token",
    // saved as typed, spaces included
    fillCreate: () =>
      userEvent.type(screen.getByLabelText("Value"), " xoxb-1 "),
    createRoute: "http-request-secret-post",
    createBody: {
      name: "slack_bot_token",
      value: " xoxb-1 ",
      // never typed: the allowed origins start as the service lists them for the name
      allowed_hosts: ["https://slack.com"],
    },
    shown: { label: "Allowed origins", value: "https://crm.acme.com" },
    fillEdit: () => userEvent.type(screen.getByLabelText("Name"), "_v2"),
    editRoute: "http-request-secret-1-put",
    // the value left empty keeps the stored one, since the origins don't change
    editBody: {
      name: "crm_api_token_v2",
      allowed_hosts: ["https://crm.acme.com"],
    },
    deleteRoute: "http-request-secret-1-delete",
  },
  {
    kind: "variable",
    listUrl: "/data-studio/services/1/variables",
    stored: CRM_BASE_URL,
    newName: "erp_url",
    fillCreate: () =>
      userEvent.type(screen.getByLabelText("Value"), "https://erp.acme.com"),
    createRoute: "http-request-variable-post",
    createBody: { name: "erp_url", value: "https://erp.acme.com" },
    shown: { label: "Value", value: "https://crm.acme.com" },
    fillEdit: () =>
      replaceText(screen.getByLabelText("Value"), "https://crm.example.com"),
    editRoute: "http-request-variable-1-put",
    editBody: { name: "crm_base_url", value: "https://crm.example.com" },
    deleteRoute: "http-request-variable-1-delete",
  },
] as const;

describe("HttpRequestValuePage", () => {
  afterEach(() => {
    reinitialize();
  });

  describe.each(KINDS)("the $kind page", (kind) => {
    const pageUrl = `${kind.listUrl}/1`;

    it("creates one from a name that a row of the list fills in, with only the Definition tab, and opens its page", async () => {
      const { router } = setup({
        initialRoute: `${kind.listUrl}/new?name=${kind.newName}`,
      });

      expect(await screen.findByLabelText("Name")).toHaveValue(kind.newName);
      expect(getTabNames()).toEqual(["Definition"]);
      await kind.fillCreate();
      await save();

      expect(await getLastRequestBody(kind.createRoute)).toEqual(
        kind.createBody,
      );
      // the mock answers with a stored item of id 1
      await waitFor(() => expect(router?.location.pathname).toBe(pageUrl));
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });

    it("edits a stored one, showing what's stored, and saves what the form holds", async () => {
      setup({ initialRoute: pageUrl });

      expect(await screen.findByLabelText(kind.shown.label)).toHaveValue(
        kind.shown.value,
      );
      expect(screen.getByLabelText("Name")).toHaveValue(kind.stored.name);
      await kind.fillEdit();
      await save();

      expect(await getLastRequestBody(kind.editRoute)).toEqual(kind.editBody);
      await waitFor(() =>
        expect(
          within(getHeader()).queryByRole("button", { name: "Save" }),
        ).not.toBeInTheDocument(),
      );
    });

    it("shows a stored one in the dependency graph on its Dependencies tab, keeping unsaved changes", async () => {
      const { router } = setup({ initialRoute: pageUrl });

      await userEvent.type(await screen.findByLabelText("Name"), "_v2");
      expect(getTabNames()).toEqual(["Definition", "Dependencies"]);
      await userEvent.click(
        within(getHeader()).getByRole("tab", { name: "Dependencies" }),
      );

      expect(router?.location.pathname).toBe(`${pageUrl}/dependencies`);
      expect(await screen.findByTestId("dependency-graph")).toHaveTextContent(
        `The graph of http-action-${kind.kind} 1 at ${pageUrl}/dependencies`,
      );
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

      await userEvent.click(
        within(getHeader()).getByRole("tab", { name: "Definition" }),
      );
      expect(await screen.findByLabelText("Name")).toHaveValue(
        `${kind.stored.name}_v2`,
      );

      await userEvent.click(
        within(getHeader()).getByRole("link", { name: "Services" }),
      );
      expect(
        await screen.findByText("Discard your changes?"),
      ).toBeInTheDocument();
      expect(router?.location.pathname).toBe(pageUrl);
    });

    it("has no Dependencies tab without the dependencies feature, and opens the Definition tab at its URL", async () => {
      const { router } = setup({
        initialRoute: `${pageUrl}/dependencies`,
        hasDependencies: false,
      });

      expect(await screen.findByLabelText("Name")).toBeInTheDocument();
      expect(router?.location.pathname).toBe(pageUrl);
      expect(getTabNames()).toEqual(["Definition"]);
    });

    it("deletes a stored one from its menu after a confirmation that lists the actions that use it, and goes back to the list", async () => {
      const { router } = setup({ initialRoute: pageUrl });

      await clickButton(
        await screen.findByTestId("http-request-value-header"),
        `${kind.stored.name} options`,
      );
      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Delete/ }),
      );
      const dialog = await screen.findByRole("dialog", {
        name: `Delete ${kind.stored.name}?`,
      });
      expect(await within(dialog).findByText("lookupDeal")).toBeInTheDocument();
      await clickButton(dialog, "Delete");

      await waitFor(() =>
        expect(fetchMock.callHistory.called(kind.deleteRoute)).toBe(true),
      );
      await waitFor(() => expect(router?.location.pathname).toBe(kind.listUrl));
    });

    it("goes back to the list on Cancel of a new one", async () => {
      const { router } = setup({ initialRoute: `${kind.listUrl}/new` });

      await screen.findByLabelText("Name");
      await clickButton(getHeader(), "Cancel");

      await waitFor(() => expect(router?.location.pathname).toBe(kind.listUrl));
    });
  });

  describe("secrets", () => {
    const SECRET_URL = "/data-studio/services/1/secrets/1";

    it("asks for the value again when the allowed origins change", async () => {
      setup({ initialRoute: SECRET_URL });

      await userEvent.type(
        await screen.findByLabelText("Allowed origins"),
        "{enter}https://api.acme.com",
      );
      await waitFor(() =>
        expect(
          within(getHeader()).getByRole("button", { name: "Save" }),
        ).toBeDisabled(),
      );

      await userEvent.type(screen.getByLabelText("Value"), SECRET_VALUE);
      await save();

      expect(await getLastRequestBody("http-request-secret-1-put")).toEqual({
        name: "crm_api_token",
        value: SECRET_VALUE,
        allowed_hosts: ["https://crm.acme.com", "https://api.acme.com"],
      });
    });

    it("doesn't ask for the value when the origins only change in case or order", async () => {
      setup({
        initialRoute: SECRET_URL,
        secrets: [
          {
            ...CRM_API_TOKEN,
            allowed_hosts: ["https://crm.acme.com", "https://api.acme.com"],
          },
        ],
      });

      await replaceText(
        await screen.findByLabelText("Allowed origins"),
        "https://API.acme.com{enter}https://crm.acme.com",
      );
      await save();

      expect(await getLastRequestBody("http-request-secret-1-put")).toEqual({
        name: "crm_api_token",
        allowed_hosts: ["https://API.acme.com", "https://crm.acme.com"],
      });
    });

    it("never shows a secret's value after it's saved", async () => {
      setup({ initialRoute: SECRET_URL });

      await userEvent.type(await screen.findByLabelText("Value"), SECRET_VALUE);
      await save();
      await waitFor(() =>
        expect(
          within(getHeader()).queryByRole("button", { name: "Save" }),
        ).not.toBeInTheDocument(),
      );

      const value = screen.getByLabelText("Value");
      expect(value).toHaveValue("");
      expect(value).toHaveAttribute("type", "password");
      expect(document.body).not.toHaveTextContent(SECRET_VALUE);
    });

    it("refuses a value that is only whitespace", async () => {
      setup({ initialRoute: "/data-studio/services/1/secrets/new?name=erp" });

      await userEvent.type(
        await screen.findByLabelText("Allowed origins"),
        "erp.acme.com",
      );
      await userEvent.type(screen.getByLabelText("Value"), "   ");

      await waitFor(() =>
        expect(
          within(getHeader()).getByRole("button", { name: "Save" }),
        ).toBeDisabled(),
      );
    });

    it("shows an origin the backend refuses on the origins field", async () => {
      const message = "The origins a secret may be sent to, at least one.";
      setup({ initialRoute: "/data-studio/services/1/secrets/new?name=erp" });
      fetchMock.modifyRoute("http-request-secret-post", {
        response: { status: 400, body: { errors: { allowed_hosts: message } } },
      });

      await userEvent.type(
        await screen.findByLabelText("Allowed origins"),
        "erp.acme.com",
      );
      await userEvent.type(screen.getByLabelText("Value"), SECRET_VALUE);
      await save();

      expect(await screen.findByText(message)).toBeInTheDocument();
      expect(screen.getByLabelText("Allowed origins")).toHaveAttribute(
        "aria-invalid",
        "true",
      );
    });

    it("shows the backend's refusal to change the origins without the value under the form, since it names no field", async () => {
      const message =
        "Changing the allowed hosts of a secret requires its value.";
      setup({ initialRoute: SECRET_URL });
      fetchMock.modifyRoute("http-request-secret-1-put", {
        response: { status: 400, body: message },
      });

      await userEvent.type(await screen.findByLabelText("Name"), "_v2");
      await save();

      expect(await screen.findByRole("alert")).toHaveTextContent(message);
    });

    it("sets a stored secret that isn't set, with the origins its service lists, and has no menu", async () => {
      setup({
        initialRoute: "/data-studio/services/1/secrets/2",
        secrets: [
          CRM_API_TOKEN,
          createMockHttpRequestSecret({
            id: 2,
            name: "slack_bot_token",
            allowed_hosts: [],
            set: false,
          }),
        ],
      });

      expect(await screen.findByLabelText("Name")).toHaveValue(
        "slack_bot_token",
      );
      expect(
        within(getHeader()).queryByRole("button", {
          name: "slack_bot_token options",
        }),
      ).not.toBeInTheDocument();
      await userEvent.type(screen.getByLabelText("Value"), "xoxb-1");
      await save();

      expect(await getLastRequestBody("http-request-secret-2-put")).toEqual({
        name: "slack_bot_token",
        value: "xoxb-1",
        allowed_hosts: ["https://slack.com"],
      });
    });

    it("keeps a secret editable under a read-only remote sync, since this instance sets it", async () => {
      setup({ initialRoute: SECRET_URL, isRemoteSyncReadOnly: true });

      expect(await screen.findByLabelText("Name")).toBeEnabled();
      expect(
        within(getHeader()).getByRole("button", {
          name: "crm_api_token options",
        }),
      ).toBeEnabled();
    });
  });

  describe("variables", () => {
    const ERP_URL_PAGE = "/data-studio/services/1/variables/2";
    const UNSET_ERP_URL = createMockHttpRequestVariable({
      id: 2,
      name: "erp_url",
      value: null,
      set: false,
    });
    const SERVICE_WITH_DEFAULT = createMockHttpService({
      id: 1,
      variables: [{ name: "crm_base_url", default: "https://crm.default.com" }],
    });

    it("sets a stored variable that isn't set, and has no menu", async () => {
      setup({
        initialRoute: ERP_URL_PAGE,
        variables: [CRM_BASE_URL, UNSET_ERP_URL],
      });

      expect(await screen.findByLabelText("Value")).toHaveValue("");
      expect(
        within(getHeader()).queryByRole("button", { name: "erp_url options" }),
      ).not.toBeInTheDocument();
      await userEvent.type(
        screen.getByLabelText("Value"),
        "https://erp.acme.com",
      );
      await save();

      expect(await getLastRequestBody("http-request-variable-2-put")).toEqual({
        name: "erp_url",
        value: "https://erp.acme.com",
      });
    });

    it("unsets a variable whose value is cleared when its service gives a default, which then applies", async () => {
      setup({
        initialRoute: "/data-studio/services/1/variables/1",
        service: SERVICE_WITH_DEFAULT,
      });

      const input = await screen.findByLabelText("Value");
      await userEvent.clear(input);
      expect(input).toHaveAttribute("placeholder", "https://crm.default.com");
      await save();

      expect(await getLastRequestBody("http-request-variable-1-put")).toEqual({
        name: "crm_base_url",
        value: null,
      });
    });

    it("needs a value for a variable whose service gives no default", async () => {
      setup({ initialRoute: "/data-studio/services/1/variables/1" });

      await userEvent.clear(await screen.findByLabelText("Value"));

      await waitFor(() =>
        expect(
          within(getHeader()).getByRole("button", { name: "Save" }),
        ).toBeDisabled(),
      );
    });
  });
});
