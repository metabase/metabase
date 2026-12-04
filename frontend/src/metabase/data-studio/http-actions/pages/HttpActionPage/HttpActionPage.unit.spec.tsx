import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionProvidersEndpoint,
  setupCreateHttpActionEndpoint,
  setupHttpActionsEndpoints,
  setupHttpRequestEnvsEndpoint,
  setupHttpRequestSecretsEndpoint,
  setupTestActionEndpoint,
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
import { Outlet, Route } from "metabase/router";
import type {
  ActionProvider,
  DataApp,
  HttpAction,
  HttpRequestEnv,
  HttpRequestSecret,
} from "metabase-types/api";
import {
  createMockActionProvider,
  createMockActionProviderTemplate,
  createMockActionTestResult,
  createMockDataApp,
  createMockHttpProviderAction,
  createMockHttpRequestAction,
  createMockHttpRequestSecret,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { getDataStudioHttpActionRoutes } from "../../routes";

const REQUEST_DISCOUNT = createMockHttpRequestAction({
  id: 1,
  name: "requestDiscount",
  http_action: {
    parameters: [
      { slug: "deal_id", type: "integer", required: true },
      { slug: "legacy", type: "string" },
    ],
    secrets: ["crm_api_token"],
    env: ["crm_base_url"],
    request: {
      method: "POST",
      url: "{{env.crm_base_url}}/deals/{{params.deal_id}}",
      headers: { Authorization: "Bearer {{secrets.crm_api_token}}" },
      body: { type: "json", content: { source: "metabase" } },
    },
    response: {
      result: { request_id: { path: "data.id", type: "string" } },
    },
  },
});

const WITH_INTEGER_DEFAULT = createMockHttpRequestAction({
  ...REQUEST_DISCOUNT,
  http_action: {
    ...REQUEST_DISCOUNT.http_action,
    parameters: [{ slug: "deal_id", type: "integer", default: 5 }],
  },
});

const WITH_EVERY_PARAMETER_TYPE = createMockHttpRequestAction({
  ...REQUEST_DISCOUNT,
  http_action: {
    ...REQUEST_DISCOUNT.http_action,
    parameters: [
      {
        slug: "deal_id",
        name: "Deal",
        type: "integer",
        required: true,
        min: 1,
        max: 100,
      },
      { slug: "tier", name: "Tier", type: "enum", values: ["gold", "silver"] },
      { slug: "note", name: "Note", type: "string", max_length: 1000 },
      { slug: "code", name: "Code", type: "string", max_length: 255 },
      { slug: "urgent", name: "Urgent", type: "boolean" },
      { slug: "notify", name: "Notify", type: "boolean", default: false },
      { slug: "due", name: "Due", type: "date" },
      { slug: "send_at", name: "Send at", type: "datetime" },
      {
        slug: "source",
        name: "Source",
        type: "string",
        hidden: true,
        default: "metabase",
      },
    ],
  },
});

// a big integer and a decimal that JSON.parse would rewrite, so that a body shown as it arrived can be told apart
const TEST_RESPONSE_BODY =
  '{"data":{"id":"r_1","n":12345678901234567890,"x":1.50,"items":[{"sku.code":"A1"}]}}';

const TEST_RUN = createMockActionTestResult({
  request: {
    method: "POST",
    url: "https://crm.acme.com/deals/5",
    headers: { Authorization: "Bearer ***" },
    body: '{"source":"metabase"}',
  },
  response: {
    status: 201,
    headers: { "x-request-id": "abc" },
    body: TEST_RESPONSE_BODY,
    truncated: false,
  },
  result: { request_id: "r_1" },
});

const SALES_APP = createMockDataApp({
  id: 1,
  slug: "sales",
  name: "Sales",
  allowed_actions: [REQUEST_DISCOUNT.entity_id],
});

const SUPPORT_APP = createMockDataApp({
  id: 2,
  slug: "support",
  name: "Support",
  allowed_actions: [],
});

type SetupOpts = {
  action?: HttpAction;
  initialRoute?: string;
  apps?: DataApp[];
  providers?: ActionProvider[];
  providersDelayMs?: number;
  secrets?: HttpRequestSecret[];
  envs?: HttpRequestEnv[];
  isRemoteSyncReadOnly?: boolean;
};

function setup({
  action = REQUEST_DISCOUNT,
  initialRoute = `/data-studio/http-actions/${action.id}`,
  apps = [SALES_APP, SUPPORT_APP],
  providers = [createMockActionProvider()],
  providersDelayMs,
  secrets = [],
  envs = [],
  isRemoteSyncReadOnly = false,
}: SetupOpts = {}) {
  setupHttpActionsEndpoints([action]);
  setupActionProvidersEndpoint(providers, { delay: providersDelayMs });
  setupHttpRequestSecretsEndpoint(secrets);
  setupHttpRequestEnvsEndpoint(envs);
  PLUGIN_DATA_APPS.useDataApps = () => ({ data: apps, isLoading: false });
  // the plugin reads the token features that `mockSettings` sets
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
    <Route path="/data-studio">{getDataStudioHttpActionRoutes(Outlet)}</Route>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: state,
    },
  );

  return { router };
}

function getLastTestBody(): unknown {
  const body = fetchMock.callHistory.lastCall("action-test")?.options.body;
  return body === undefined ? undefined : JSON.parse(String(body));
}

function getLastSaveBody(method: "POST" | "PUT"): unknown {
  const route =
    method === "POST"
      ? "path:/api/action"
      : `path:/api/action/${REQUEST_DISCOUNT.id}`;
  const body = fetchMock.callHistory.lastCall(route, { method })?.options.body;
  return body === undefined ? undefined : JSON.parse(String(body));
}

function getTextInputs() {
  const inputs = screen.getAllByRole("textbox");
  expect(inputs.length).toBeGreaterThan(0);
  return inputs;
}

async function pickOption(label: string, option: string) {
  await userEvent.click(screen.getByLabelText(label));
  await userEvent.click(await screen.findByRole("option", { name: option }));
}

async function replaceText(element: HTMLElement, text: string) {
  await userEvent.clear(element);
  await userEvent.click(element);
  await userEvent.paste(text);
}

async function sendTest() {
  await userEvent.type(
    await screen.findByRole("textbox", { name: /Deal/ }),
    "5",
  );
  await userEvent.click(screen.getByRole("button", { name: /Send/ }));
}

function getBodyText(region: HTMLElement) {
  return within(region).getByTestId("http-action-test-body").textContent;
}

async function openPicker() {
  await userEvent.click(
    within(screen.getByRole("region", { name: "Result" })).getByRole("button", {
      name: "Pick from the last test response",
    }),
  );
}

const STALE_RESPONSE_MESSAGE =
  "This response is from before your latest changes.";

const TEMPLATE_ACTION = createMockHttpProviderAction({
  id: 2,
  http_action_provider: {
    template: "github/create_issue",
    parameters: {
      body: { hidden: true, default: "Filed from Metabase" },
    },
  },
});

const TEMPLATE_PROVIDERS = [
  createMockActionProvider({
    templates: [
      createMockActionProviderTemplate({
        parameters: [
          { slug: "title", name: "Title", type: "string" },
          { slug: "body", name: "Body", type: "string" },
        ],
      }),
    ],
  }),
];

describe("HttpActionPage", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 1000 });
  });

  afterEach(() => {
    reinitialize();
  });

  describe("definition", () => {
    it("defaults the body to None for GET and DELETE, and disables it for GET", async () => {
      setup({ initialRoute: "/data-studio/http-actions/new" });

      const bodyType = await screen.findByLabelText("Body type");
      expect(bodyType).toHaveValue("JSON");
      expect(bodyType).toBeEnabled();

      await pickOption("Method", "GET");
      expect(screen.getByLabelText("Body type")).toHaveValue("None");
      expect(screen.getByLabelText("Body type")).toBeDisabled();

      await pickOption("Method", "DELETE");
      expect(screen.getByLabelText("Body type")).toHaveValue("None");
      expect(screen.getByLabelText("Body type")).toBeEnabled();

      await pickOption("Method", "PUT");
      expect(screen.getByLabelText("Body type")).toHaveValue("JSON");
    });

    it("shows the declared secrets and variables, set or not set", async () => {
      setup({ secrets: [createMockHttpRequestSecret()] });

      const secrets = await screen.findByRole("region", { name: "Secrets" });
      const secret = within(secrets).getByRole("listitem", {
        name: "crm_api_token",
      });
      const variables = screen.getByRole("region", { name: "Variables" });
      const variable = within(variables).getByRole("listitem", {
        name: "crm_base_url",
      });
      await waitFor(() => expect(secret).toHaveTextContent("Set"));
      expect(secret).not.toHaveTextContent("Not set");
      expect(variable).toHaveTextContent("Not set");
    });

    it("completes placeholders in the URL", async () => {
      setup();

      const url = await screen.findByLabelText("URL");
      await replaceText(url, "https://crm.acme.com/{{par");
      await userEvent.click(
        await screen.findByRole("option", { name: "params.deal_id" }),
      );

      expect(url).toHaveValue("https://crm.acme.com/{{params.deal_id}}");
    });

    it("completes the first suggested placeholder on Enter", async () => {
      setup();

      const header = within(
        await screen.findByRole("region", { name: "Headers" }),
      ).getByLabelText("Header value");
      await userEvent.clear(header);
      // `{{` types one brace
      await userEvent.type(header, "Key {{{{req{enter}");

      expect(header).toHaveValue("Key {{request.id}}");
    });

    it("shows an undeclared secret that the save refused next to the secrets, until it is declared", async () => {
      setup({
        action: createMockHttpRequestAction({
          ...REQUEST_DISCOUNT,
          http_action: {
            ...REQUEST_DISCOUNT.http_action,
            secrets: [],
          },
        }),
      });
      fetchMock.modifyRoute(`http-action-${REQUEST_DISCOUNT.id}-put`, {
        response: {
          status: 400,
          body: {
            errors: {
              "http_action.secrets":
                "These placeholders aren't declared in secrets: {{secrets.crm_api_token}}.",
            },
          },
        },
      });

      await replaceText(
        await screen.findByLabelText("URL"),
        "https://crm.acme.com/deals/{{params.deal_id}}",
      );
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      const secrets = screen.getByRole("region", { name: "Secrets" });
      expect(
        await within(secrets).findByText(
          "These placeholders aren't declared in secrets: {{secrets.crm_api_token}}.",
        ),
      ).toBeInTheDocument();

      await userEvent.type(
        within(secrets).getByLabelText("Add a secret"),
        "crm_api_token{enter}",
      );
      expect(
        within(secrets).queryByText(
          "These placeholders aren't declared in secrets: {{secrets.crm_api_token}}.",
        ),
      ).not.toBeInTheDocument();
    });

    it("saves the whole definition", async () => {
      setup();

      await screen.findByLabelText("Method");
      await pickOption("Method", "PATCH");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toEqual({
          name: "requestDiscount",
          http_action: {
            ...REQUEST_DISCOUNT.http_action,
            request: {
              ...REQUEST_DISCOUNT.http_action.request,
              method: "PATCH",
            },
          },
        }),
      );
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });

    it("writes back what an edit doesn't change as it's stored", async () => {
      const action = createMockHttpRequestAction({
        id: REQUEST_DISCOUNT.id,
        http_action: {
          parameters: [{ slug: "deal_id", type: "integer", required: false }],
          request: {
            method: "POST",
            url: "https://crm.acme.com/deals/{{params.deal_id}}",
            query: {},
            body: { type: "none" },
            sign_identity: false,
          },
          response: { result: { id: { type: "string" } } },
        },
      });
      setup({ action });

      await replaceText(
        await screen.findByLabelText("URL"),
        "https://crm.acme.com/v2/deals/{{params.deal_id}}",
      );
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toEqual({
          name: action.name,
          http_action: {
            ...action.http_action,
            request: {
              ...action.http_action.request,
              url: "https://crm.acme.com/v2/deals/{{params.deal_id}}",
            },
          },
        }),
      );
    });

    it("asks for a number when the timeout's text isn't one", async () => {
      setup({
        action: createMockHttpRequestAction({
          ...REQUEST_DISCOUNT,
          http_action: {
            ...REQUEST_DISCOUNT.http_action,
            request: { ...REQUEST_DISCOUNT.http_action.request, timeout_ms: 5 },
          },
        }),
      });

      const timeout = await screen.findByRole("textbox", { name: "Timeout" });
      expect(timeout).toHaveValue("5");
      await userEvent.type(timeout, "-", {
        initialSelectionStart: 0,
        initialSelectionEnd: 1,
      });

      expect(timeout).toHaveValue("-");
      expect(screen.getByText("Enter a number.")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("asks for a name on a row that has a value", async () => {
      setup();

      const headers = await screen.findByRole("region", { name: "Headers" });
      await userEvent.click(
        within(headers).getByRole("button", { name: /Add header/ }),
      );
      const values = within(headers).getAllByLabelText("Header value");
      await userEvent.type(values[values.length - 1], "abc");

      expect(
        within(headers).getAllByText("This row needs a name."),
      ).toHaveLength(1);
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("isn't dirty once a switch is turned back", async () => {
      setup();

      const identity = await screen.findByRole("switch", {
        name: /^Send the user's identity/,
      });
      await userEvent.click(identity);
      expect(screen.getByRole("button", { name: "Save" })).toBeInTheDocument();
      await userEvent.click(identity);

      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });

    it("creates an action and opens it", async () => {
      const { router } = setup({
        initialRoute: "/data-studio/http-actions/new",
      });
      setupCreateHttpActionEndpoint(
        createMockHttpRequestAction({ id: 7, name: "lookupDeal" }),
      );

      const save = await screen.findByRole("button", { name: "Save" });
      await userEvent.type(screen.getByPlaceholderText("Name"), "lookup deal");
      await userEvent.type(
        screen.getByLabelText("URL"),
        "https://crm.acme.com",
      );
      expect(save).toBeDisabled();
      expect(
        screen.getByText(
          "The name must start with a letter and hold only letters, digits and underscores.",
        ),
      ).toBeInTheDocument();

      await replaceText(screen.getByPlaceholderText("Name"), "lookupDeal");
      await userEvent.click(save);

      await waitFor(() =>
        expect(router?.location.pathname).toBe("/data-studio/http-actions/7"),
      );
      expect(getLastSaveBody("POST")).toEqual({
        name: "lookupDeal",
        type: "http_action",
        http_action: {
          request: {
            method: "POST",
            url: "https://crm.acme.com",
          },
        },
      });
    });

    it("keeps unsaved changes across tabs and asks before leaving them", async () => {
      const { router } = setup();

      await replaceText(
        await screen.findByLabelText("URL"),
        "https://crm.acme.com/deals",
      );
      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      await userEvent.click(screen.getByRole("tab", { name: "Definition" }));
      expect(screen.getByLabelText("URL")).toHaveValue(
        "https://crm.acme.com/deals",
      );
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("link", { name: "HTTP actions" }));
      expect(
        await screen.findByText("Discard your changes?"),
      ).toBeInTheDocument();
      expect(router?.location.pathname).toBe("/data-studio/http-actions/1");
    });
  });

  describe("parameters", () => {
    it("adds a parameter for each new placeholder and flags those no placeholder uses", async () => {
      setup();

      await replaceText(
        await screen.findByLabelText("URL"),
        "{{env.crm_base_url}}/deals/{{params.deal_id}}?note={{params.note}}",
      );
      await userEvent.click(screen.getByRole("tab", { name: "Parameters" }));

      const list = screen.getByRole("list", { name: "Parameters" });
      const items = within(list).getAllByRole("listitem");
      expect(items.map((item) => item.getAttribute("aria-label"))).toEqual([
        "deal_id",
        "legacy",
        "note",
      ]);
      expect(within(items[1]).getByText("Not used")).toBeInTheDocument();
      expect(within(items[0]).queryByText("Not used")).not.toBeInTheDocument();
      expect(within(items[2]).queryByText("Not used")).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            parameters: [
              { slug: "deal_id", type: "integer", required: true },
              { slug: "legacy", type: "string" },
              { slug: "note", type: "string", required: true },
            ],
          },
        }),
      );
    });

    it("edits a parameter in its details, and needs a default for a hidden one", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "deal_id" })).getByRole(
          "button",
        ),
      );
      await userEvent.click(screen.getByRole("switch", { name: /^Hidden/ }));

      expect(
        screen.getByText("A hidden parameter needs a default."),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.type(screen.getByLabelText("Default"), "42");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            parameters: [
              {
                slug: "deal_id",
                type: "integer",
                required: true,
                hidden: true,
                default: 42,
              },
              { slug: "legacy", type: "string" },
            ],
          },
        }),
      );
    });

    it("takes decimal and negative numbers in a number parameter's default and limits", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "legacy" })).getByRole(
          "button",
        ),
      );
      await pickOption("Type", "Number");
      await userEvent.type(screen.getByLabelText("Default"), "1.5");
      await userEvent.type(screen.getByLabelText("Minimum"), "-2");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            parameters: [
              { slug: "deal_id" },
              { slug: "legacy", type: "number", default: 1.5, min: -2 },
            ],
          },
        }),
      );
    });

    it("isn't dirty once a parameter's switch is turned back", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "legacy" })).getByRole(
          "button",
        ),
      );
      const required = screen.getByRole("switch", { name: /^Required/ });
      await userEvent.click(required);
      expect(screen.getByRole("button", { name: "Save" })).toBeInTheDocument();
      await userEvent.click(required);

      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });

    it("asks for a number when a number field's text isn't one, and puts back the stored one on Cancel", async () => {
      setup({
        action: createMockHttpRequestAction({
          ...REQUEST_DISCOUNT,
          http_action: {
            ...REQUEST_DISCOUNT.http_action,
            parameters: [
              { slug: "deal_id", type: "integer", required: true, min: 3 },
            ],
          },
        }),
      });

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "deal_id" })).getByRole(
          "button",
        ),
      );
      const minimum = screen.getByLabelText("Minimum");
      expect(minimum).toHaveValue("3");
      await userEvent.type(minimum, "-", {
        initialSelectionStart: 0,
        initialSelectionEnd: 1,
      });

      expect(minimum).toHaveValue("-");
      expect(screen.getByText("Enter a number.")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

      expect(screen.getByLabelText("Minimum")).toHaveValue("3");
      expect(screen.queryByText("Enter a number.")).not.toBeInTheDocument();
    });

    it("asks for a number when an integer default is only a minus sign", async () => {
      setup({ action: WITH_INTEGER_DEFAULT });

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "deal_id" })).getByRole(
          "button",
        ),
      );
      const defaultInput = screen.getByLabelText("Default");
      expect(defaultInput).toHaveValue("5");
      await userEvent.type(defaultInput, "-", {
        initialSelectionStart: 0,
        initialSelectionEnd: 1,
      });

      expect(defaultInput).toHaveValue("-");
      expect(screen.getByText("Enter a number.")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("takes a negative integer default", async () => {
      setup({ action: WITH_INTEGER_DEFAULT });

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "deal_id" })).getByRole(
          "button",
        ),
      );
      await userEvent.type(screen.getByLabelText("Default"), "-5", {
        initialSelectionStart: 0,
        initialSelectionEnd: 1,
      });
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            parameters: [{ slug: "deal_id", type: "integer", default: -5 }],
          },
        }),
      );
    });

    it("doesn't ask for a number while a decimal is typed", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "legacy" })).getByRole(
          "button",
        ),
      );
      await pickOption("Type", "Number");
      const typed: [string, string][] = [
        ["Default", "0.05"],
        ["Maximum", "2.50"],
      ];
      for (const [label, text] of typed) {
        await userEvent.click(screen.getByLabelText(label));
        for (const character of text) {
          await userEvent.keyboard(character);
          expect(screen.queryByText("Enter a number.")).not.toBeInTheDocument();
          expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
        }
        expect(screen.getByLabelText(label)).toHaveValue(text);
      }
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            parameters: [
              { slug: "deal_id" },
              { slug: "legacy", type: "number", default: 0.05, max: 2.5 },
            ],
          },
        }),
      );
    });
  });

  describe("response", () => {
    it("edits result fields as name, path and type", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("tab", { name: "Response" }),
      );
      const result = screen.getByRole("region", { name: "Result" });
      expect(within(result).getByLabelText("Field name")).toHaveValue(
        "request_id",
      );
      expect(within(result).getByLabelText("Field path")).toHaveValue(
        "data.id",
      );
      expect(within(result).getByLabelText("Field type")).toHaveValue("String");

      await userEvent.click(
        within(result).getByRole("button", { name: /Add field/ }),
      );
      const names = within(result).getAllByLabelText("Field name");
      await userEvent.type(names[1], "items");
      await userEvent.type(
        within(result).getAllByLabelText("Field path")[1],
        "data.items",
      );
      await userEvent.click(within(result).getAllByLabelText("Field type")[1]);
      await userEvent.click(
        await screen.findByRole("option", { name: "JSON" }),
      );
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            response: {
              result: {
                request_id: { path: "data.id", type: "string" },
                items: { path: "data.items", type: "json" },
              },
            },
          },
        }),
      );
    });
  });

  describe("test", () => {
    it("has its tab between Response and Used by", async () => {
      setup();

      await screen.findByLabelText("URL");
      expect(
        screen.getAllByRole("tab").map((tab) => tab.getAttribute("aria-label")),
      ).toEqual(["Definition", "Parameters", "Response", "Test", "Used by"]);
    });

    it("builds its form from the typed parameters, without the hidden ones", async () => {
      setup({
        action: WITH_EVERY_PARAMETER_TYPE,
        initialRoute: "/data-studio/http-actions/1/test",
      });

      const form = await screen.findByRole("region", { name: "Parameters" });
      const deal = within(form).getByRole("textbox", { name: /Deal/ });
      expect(deal).toBeRequired();
      await userEvent.type(deal, "150");
      await userEvent.tab();
      expect(deal).toHaveValue("100");
      await userEvent.clear(deal);
      await userEvent.type(deal, "0");
      await userEvent.tab();
      expect(deal).toHaveValue("1");

      await userEvent.click(within(form).getByLabelText("Tier"));
      expect(
        await screen.findByRole("option", { name: "gold" }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("option", { name: "silver" }),
      ).toBeInTheDocument();
      expect(within(form).getByLabelText("Tier")).not.toBeRequired();

      expect(within(form).getByLabelText("Note").tagName).toBe("TEXTAREA");
      expect(within(form).getByLabelText("Code").tagName).toBe("INPUT");
      expect(
        within(form).getByRole("checkbox", { name: "Notify" }),
      ).not.toBeChecked();
      expect(
        within(form).queryByRole("checkbox", { name: "Urgent" }),
      ).not.toBeInTheDocument();
      expect(within(form).getByLabelText("Urgent")).toHaveValue("");
      expect(within(form).getByLabelText("Due")).toHaveAttribute(
        "type",
        "date",
      );
      expect(within(form).getByLabelText("Send at")).toHaveAttribute(
        "type",
        "datetime-local",
      );
      expect(within(form).queryByLabelText("Source")).not.toBeInTheDocument();
    });

    it("sends the draft, unsaved edits included, to the test endpoint", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup();
      const url = "https://crm.acme.com/v2/deals/{{params.deal_id}}";

      await replaceText(await screen.findByLabelText("URL"), url);
      await userEvent.click(screen.getByRole("tab", { name: "Test" }));
      await sendTest();

      await waitFor(() =>
        expect(getLastTestBody()).toEqual({
          action: {
            type: "http_action",
            http_action: {
              ...REQUEST_DISCOUNT.http_action,
              request: { ...REQUEST_DISCOUNT.http_action.request, url },
            },
          },
          parameters: { deal_id: 5 },
        }),
      );
      expect(fetchMock.callHistory.calls("action-test")).toHaveLength(1);
    });

    it("sends a boolean and a date, and leaves out an optional boolean that isn't set", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({
        action: WITH_EVERY_PARAMETER_TYPE,
        initialRoute: "/data-studio/http-actions/1/test",
      });

      const form = await screen.findByRole("region", { name: "Parameters" });
      await userEvent.type(
        within(form).getByRole("textbox", { name: /Deal/ }),
        "5",
      );
      await userEvent.click(
        within(form).getByRole("checkbox", { name: "Notify" }),
      );
      await userEvent.type(within(form).getByLabelText("Due"), "2026-01-31");
      await userEvent.click(within(form).getByRole("button", { name: /Send/ }));

      await waitFor(() =>
        expect(getLastTestBody()).toEqual({
          action: expect.anything(),
          parameters: { deal_id: 5, notify: true, due: "2026-01-31" },
        }),
      );

      await pickOption("Urgent", "False");
      await userEvent.click(within(form).getByRole("button", { name: /Send/ }));

      await waitFor(() =>
        expect(getLastTestBody()).toEqual({
          action: expect.anything(),
          parameters: {
            deal_id: 5,
            urgent: false,
            notify: true,
            due: "2026-01-31",
          },
        }),
      );
    });

    it("sends a new action that has no name yet", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({ initialRoute: "/data-studio/http-actions/new" });

      await userEvent.type(
        await screen.findByLabelText("URL"),
        "https://crm.acme.com",
      );
      await userEvent.click(screen.getByRole("tab", { name: "Test" }));
      await userEvent.click(screen.getByRole("button", { name: /Send/ }));

      await waitFor(() =>
        expect(getLastTestBody()).toEqual({
          action: {
            type: "http_action",
            http_action: {
              request: { method: "POST", url: "https://crm.acme.com" },
            },
          },
          parameters: {},
        }),
      );
    });

    it("doesn't send a value that its parameter's type no longer takes", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({ initialRoute: "/data-studio/http-actions/1/test" });

      await userEvent.type(
        await screen.findByRole("textbox", { name: "Legacy" }),
        "abc",
      );
      await userEvent.click(screen.getByRole("tab", { name: "Parameters" }));
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "legacy" })).getByRole(
          "button",
        ),
      );
      await pickOption("Type", "Integer");
      await userEvent.click(screen.getByRole("tab", { name: "Test" }));
      await sendTest();

      await waitFor(() =>
        expect(getLastTestBody()).toMatchObject({
          parameters: { deal_id: 5 },
        }),
      );
      expect(getLastTestBody()).not.toHaveProperty("parameters.legacy");
    });

    it("doesn't send while a number field's text isn't a number", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({ initialRoute: "/data-studio/http-actions/1/test" });

      await userEvent.type(
        await screen.findByRole("textbox", { name: /Deal/ }),
        "-",
      );

      const panel = screen.getByTestId("http-action-test-panel");
      expect(within(panel).getByText("Enter a number.")).toBeInTheDocument();
      expect(
        within(panel).getByText("Enter a number in each number field."),
      ).toBeInTheDocument();
      expect(
        within(panel).getByRole("button", { name: /Send/ }),
      ).toBeDisabled();
    });

    it("doesn't send while the draft has an error, and says why", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup();

      const headers = await screen.findByRole("region", { name: "Headers" });
      await userEvent.click(
        within(headers).getByRole("button", { name: /Add header/ }),
      );
      const values = within(headers).getAllByLabelText("Header value");
      await userEvent.type(values[values.length - 1], "abc");
      await userEvent.click(screen.getByRole("tab", { name: "Test" }));
      await userEvent.type(
        await screen.findByRole("textbox", { name: /Deal/ }),
        "5",
      );

      const panel = screen.getByTestId("http-action-test-panel");
      expect(
        within(panel).getByText("This row needs a name."),
      ).toBeInTheDocument();
      const send = within(panel).getByRole("button", { name: /Send/ });
      expect(send).toBeDisabled();
      await userEvent.click(send);
      expect(fetchMock.callHistory.calls("action-test")).toHaveLength(0);
    });

    it("shows the request, the raw response and what the app gets", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({ initialRoute: "/data-studio/http-actions/1/test" });

      await sendTest();

      const request = await screen.findByRole("region", { name: "Request" });
      expect(
        within(request).getByText("POST https://crm.acme.com/deals/5"),
      ).toBeInTheDocument();
      expect(within(request).getByText("Authorization")).toBeInTheDocument();
      expect(within(request).getByText("Bearer ***")).toBeInTheDocument();
      expect(getBodyText(request)).toBe('{"source":"metabase"}');

      const response = screen.getByRole("region", { name: "Raw response" });
      expect(within(response).getByText("201")).toBeInTheDocument();
      expect(within(response).getByText("x-request-id")).toBeInTheDocument();
      expect(within(response).getByText("abc")).toBeInTheDocument();
      expect(getBodyText(response)).toBe(TEST_RESPONSE_BODY);
      expect(within(response).queryByText(/1 MB/)).not.toBeInTheDocument();

      const app = screen.getByRole("region", { name: "What the app gets" });
      expect(getBodyText(app)).toBe(
        JSON.stringify({ request_id: "r_1" }, null, 2),
      );
    });

    it("shows the normalized error that the app gets", async () => {
      setupTestActionEndpoint(
        createMockActionTestResult({
          response: {
            status: 422,
            headers: {},
            body: '{"error":{"message":"The deal is closed"}}',
            truncated: false,
          },
          result: undefined,
          error: {
            message: "The deal is closed",
            "error-code": "upstream-rejected",
          },
        }),
      );
      setup({ initialRoute: "/data-studio/http-actions/1/test" });

      await sendTest();

      const app = await screen.findByRole("region", {
        name: "What the app gets",
      });
      expect(getBodyText(app)).toBe(
        JSON.stringify(
          { message: "The deal is closed", "error-code": "upstream-rejected" },
          null,
          2,
        ),
      );
    });

    it("shows the error a test is refused with, without saying the app gets it", async () => {
      const error = {
        message: "The parameters are invalid: deal_id: This value must be.",
        "error-code": "invalid-parameters",
      };
      setupTestActionEndpoint({ status: 400, body: error });
      setup({ initialRoute: "/data-studio/http-actions/1/test" });

      await sendTest();

      const refusal = await screen.findByRole("region", { name: "Error" });
      expect(getBodyText(refusal)).toBe(JSON.stringify(error, null, 2));
      expect(
        within(refusal).getByText("The test endpoint refused the test."),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("region", { name: "What the app gets" }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("region", { name: "Request" }),
      ).not.toBeInTheDocument();
    });

    it("shows a raw body that isn't JSON as text, and says when it was cut", async () => {
      setupTestActionEndpoint(
        createMockActionTestResult({
          response: {
            status: 502,
            headers: {},
            body: "<html>Bad gateway",
            truncated: true,
          },
          result: undefined,
          error: {
            message: "The CRM is unavailable.",
            "error-code": "upstream-unavailable",
          },
        }),
      );
      setup({ initialRoute: "/data-studio/http-actions/1/test" });

      await sendTest();

      const response = await screen.findByRole("region", {
        name: "Raw response",
      });
      expect(getBodyText(response)).toBe("<html>Bad gateway");
      expect(
        within(response).getByText(
          "The response is over 1 MB, so only its first 1 MB shows.",
        ),
      ).toBeInTheDocument();
    });

    it("tests a template action by its id, with the template's parameters as the action narrows them", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({
        action: TEMPLATE_ACTION,
        providers: TEMPLATE_PROVIDERS,
        initialRoute: "/data-studio/http-actions/2/test",
      });

      const title = await screen.findByRole("textbox", { name: "Title" });
      expect(
        screen.getAllByRole("tab").map((tab) => tab.getAttribute("aria-label")),
      ).toEqual(["Definition", "Test", "Used by"]);
      expect(screen.queryByLabelText("Body")).not.toBeInTheDocument();
      await userEvent.type(title, "Crash on save");
      await userEvent.click(screen.getByRole("button", { name: /Send/ }));

      await waitFor(() =>
        expect(getLastTestBody()).toEqual({
          action_id: 2,
          parameters: { title: "Crash on save" },
        }),
      );
    });

    it("shows a loader instead of a template action's test form until its template loads", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({
        action: TEMPLATE_ACTION,
        providers: TEMPLATE_PROVIDERS,
        providersDelayMs: 300,
        initialRoute: "/data-studio/http-actions/2/test",
      });

      await screen.findByRole("tab", { name: "Test" });
      expect(screen.getByText("Loading...")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: /Send/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByText("The action has no parameters to set."),
      ).not.toBeInTheDocument();

      expect(
        await screen.findByRole("textbox", { name: "Title" }),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: /Send/ })).toBeEnabled();
    });

    it("fills a result field's path from a field picked in the last test response", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({ initialRoute: "/data-studio/http-actions/1/response" });
      const pickLabel = "Pick from the last test response";

      await userEvent.click(
        await screen.findByRole("button", { name: pickLabel }),
      );
      expect(
        await screen.findByText(
          "Send a test on the Test tab to pick a field of its JSON response.",
        ),
      ).toBeInTheDocument();

      await userEvent.click(screen.getByRole("tab", { name: "Test" }));
      await sendTest();
      await screen.findByRole("region", { name: "Raw response" });
      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      const result = screen.getByRole("region", { name: "Result" });
      await userEvent.click(
        within(result).getByRole("button", { name: pickLabel }),
      );
      await userEvent.click(
        await screen.findByRole("button", {
          name: "data.items[0]['sku.code']",
        }),
      );

      expect(within(result).getByLabelText("Field path")).toHaveValue(
        "data.items[0]['sku.code']",
      );
      expect(screen.getByRole("button", { name: "Save" })).toBeInTheDocument();
      expect(fetchMock.callHistory.calls("action-test")).toHaveLength(1);
    });

    it("shows only the first 10 items of a list in the picker", async () => {
      setupTestActionEndpoint(
        createMockActionTestResult({
          response: {
            status: 200,
            headers: {},
            body: JSON.stringify({
              items: Array.from({ length: 50 }, (_, id) => ({ id })),
            }),
            truncated: false,
          },
        }),
      );
      setup({ initialRoute: "/data-studio/http-actions/1/test" });

      await sendTest();
      await screen.findByRole("region", { name: "Raw response" });
      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      await openPicker();

      expect(
        await screen.findByRole("button", { name: "items[9]" }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "items[9].id" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "items[10]" }),
      ).not.toBeInTheDocument();
      expect(screen.getByText("and 40 more")).toBeInTheDocument();
    });

    it("says why the last test response has no fields to pick", async () => {
      setupTestActionEndpoint(
        createMockActionTestResult({
          response: {
            status: 502,
            headers: {},
            body: "<html>Bad gateway</html>",
            truncated: false,
          },
        }),
      );
      setup({ initialRoute: "/data-studio/http-actions/1/test" });

      await sendTest();
      await screen.findByRole("region", { name: "Raw response" });
      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      await openPicker();
      expect(
        await screen.findByText(
          "The last test response isn't a JSON object or list.",
        ),
      ).toBeInTheDocument();

      fetchMock.modifyRoute("action-test", {
        response: createMockActionTestResult({
          response: {
            status: 200,
            headers: {},
            body: '{"items": [1, 2',
            truncated: true,
          },
        }),
      });
      await userEvent.click(screen.getByRole("tab", { name: "Test" }));
      await userEvent.click(screen.getByRole("button", { name: /Send/ }));
      await waitFor(() =>
        expect(fetchMock.callHistory.calls("action-test")).toHaveLength(2),
      );
      await screen.findByText(
        "The response is over 1 MB, so only its first 1 MB shows.",
      );
      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      await openPicker();
      expect(
        await screen.findByText(
          "The last test response was cut at 1 MB, so it can't be read as JSON.",
        ),
      ).toBeInTheDocument();

      fetchMock.modifyRoute("action-test", {
        response: createMockActionTestResult({
          response: undefined,
          result: undefined,
          error: {
            message: "The request timed out after 10 s",
            "error-code": "upstream-timeout",
          },
        }),
      });
      await userEvent.click(screen.getByRole("tab", { name: "Test" }));
      await userEvent.click(screen.getByRole("button", { name: /Send/ }));
      await screen.findByText("No response arrived.");
      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      await openPicker();
      expect(
        await screen.findByText("The last test got no response."),
      ).toBeInTheDocument();
    });

    it("says when the last test response is from before the latest changes", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({ initialRoute: "/data-studio/http-actions/1/test" });

      await sendTest();
      await screen.findByRole("region", { name: "Raw response" });
      expect(
        screen.queryByText(STALE_RESPONSE_MESSAGE),
      ).not.toBeInTheDocument();

      // reading the response another way doesn't change what the upstream answers, so the picker still matches it
      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      await openPicker();
      await userEvent.click(
        await screen.findByRole("button", { name: "data.n" }),
      );
      expect(screen.getByLabelText("Field path")).toHaveValue("data.n");
      await openPicker();
      expect(
        await screen.findByRole("button", { name: "data.id" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByText(STALE_RESPONSE_MESSAGE),
      ).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("tab", { name: "Test" }));
      expect(
        within(screen.getByTestId("http-action-test-panel")).getByText(
          STALE_RESPONSE_MESSAGE,
        ),
      ).toBeInTheDocument();

      await userEvent.click(screen.getByRole("tab", { name: "Definition" }));
      await replaceText(
        await screen.findByLabelText("URL"),
        "https://crm.acme.com/v2/deals/{{params.deal_id}}",
      );
      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      await openPicker();
      expect(
        await screen.findByText(STALE_RESPONSE_MESSAGE),
      ).toBeInTheDocument();
    });

    it("keeps the last response to pick from when a later test is refused", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({ initialRoute: "/data-studio/http-actions/1/test" });

      await sendTest();
      await screen.findByRole("region", { name: "Raw response" });
      fetchMock.modifyRoute("action-test", {
        response: {
          status: 400,
          body: { message: "Refused", "error-code": "invalid-parameters" },
        },
      });
      await userEvent.click(screen.getByRole("button", { name: /Send/ }));
      await screen.findByRole("region", { name: "Error" });
      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      await openPicker();

      expect(
        await screen.findByRole("button", { name: "data.id" }),
      ).toBeInTheDocument();
    });

    it("tests under a read-only remote sync, but doesn't pick, which edits the draft", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({
        isRemoteSyncReadOnly: true,
        initialRoute: "/data-studio/http-actions/1/test",
      });

      await sendTest();
      await screen.findByRole("region", { name: "Raw response" });
      await userEvent.click(screen.getByRole("tab", { name: "Response" }));

      expect(
        within(screen.getByRole("region", { name: "Result" })).getByRole(
          "button",
          { name: "Pick from the last test response" },
        ),
      ).toBeDisabled();
    });
  });

  describe("read-only", () => {
    it("disables every input under a read-only remote sync, with a banner and no save or archive", async () => {
      setup({ isRemoteSyncReadOnly: true });

      expect(await screen.findByText("Managed in git")).toBeInTheDocument();
      expect(screen.getByLabelText("URL")).toBeDisabled();
      expect(screen.getByLabelText("Method")).toBeDisabled();
      expect(screen.getByLabelText("Body type")).toBeDisabled();
      expect(await screen.findByLabelText("JSON body")).toBeDisabled();
      getTextInputs().forEach((input) => expect(input).toBeDisabled());
      expect(screen.getByRole("switch")).toBeDisabled();
      expect(
        screen.queryByRole("button", { name: /Add header/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Action options" }),
      ).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      getTextInputs().forEach((input) => expect(input).toBeDisabled());
      expect(
        screen.queryByRole("button", { name: /Add field/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("used by", () => {
    it("lists the apps that list the action, with links to them", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("tab", { name: /Used by/ }),
      );

      expect(screen.getByRole("link", { name: "Sales" })).toHaveAttribute(
        "href",
        "/data-studio/apps/sales",
      );
      expect(
        screen.queryByRole("link", { name: "Support" }),
      ).not.toBeInTheDocument();
    });

    it("says when no app lists the action", async () => {
      setup({ apps: [SUPPORT_APP] });

      await userEvent.click(
        await screen.findByRole("tab", { name: /Used by/ }),
      );

      expect(
        screen.getByText("No data apps list this action"),
      ).toBeInTheDocument();
    });
  });

  describe("template actions", () => {
    it("shows the provider, template, config and bindings, read-only", async () => {
      setup({
        action: createMockHttpProviderAction({
          id: 1,
          http_action_provider: {
            template: "github/create_issue",
            config: { owner: "acme", repo: "app" },
            secrets: { github_token: "acme_github_token" },
          },
        }),
      });

      expect(await screen.findByText("GitHub")).toBeInTheDocument();
      expect(screen.getByText("Create an issue")).toBeInTheDocument();
      expect(screen.getByText("owner")).toBeInTheDocument();
      expect(screen.getByText("acme")).toBeInTheDocument();
      expect(screen.getByText("github_token")).toBeInTheDocument();
      expect(screen.getByText("acme_github_token")).toBeInTheDocument();
      expect(screen.queryByLabelText("URL")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });

    it("says that an action with an unknown template can't be edited", async () => {
      setup({
        action: createMockHttpProviderAction({
          id: 1,
          http_action_provider: { template: "github/gone" },
          status: {
            status: "broken",
            reasons: ["The template github/gone is unknown."],
          },
        }),
      });

      expect(
        await screen.findByText(
          "The template github/gone is unknown to this Metabase.",
        ),
      ).toBeInTheDocument();
      expect(
        screen.getByText(
          "To fix it, choose a valid template in git, or archive the action.",
        ),
      ).toBeInTheDocument();
      expect(screen.queryByText(/detach/)).not.toBeInTheDocument();
    });
  });

  describe("archive", () => {
    it("archives from the header menu after a confirmation that lists the apps that will stop opening", async () => {
      const { router } = setup();

      await userEvent.click(
        await screen.findByRole("button", { name: "Action options" }),
      );
      await userEvent.click(screen.getByRole("menuitem", { name: /Archive/ }));

      const dialog = await screen.findByRole("dialog");
      expect(
        within(dialog).getByText("These apps list it and will stop opening:"),
      ).toBeInTheDocument();
      expect(within(dialog).getByText("Sales")).toBeInTheDocument();
      expect(within(dialog).queryByText("Support")).not.toBeInTheDocument();

      await userEvent.click(
        within(dialog).getByRole("button", { name: "Archive" }),
      );

      await waitFor(() =>
        expect(router?.location.pathname).toBe("/data-studio/http-actions"),
      );
      expect(getLastSaveBody("PUT")).toEqual({ archived: true });
    });

    it("offers no restore or delete on an archived action the user can't change", async () => {
      setup({
        action: createMockHttpRequestAction({
          ...REQUEST_DISCOUNT,
          archived: true,
          can_write: false,
        }),
      });

      expect(
        await screen.findByText("This HTTP action is archived"),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Restore" }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Delete permanently" }),
      ).not.toBeInTheDocument();
    });

    it("says in the archive confirmation that unsaved changes will be lost", async () => {
      const { router } = setup();

      await replaceText(
        await screen.findByLabelText("URL"),
        "https://crm.acme.com/deals",
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Action options" }),
      );
      await userEvent.click(screen.getByRole("menuitem", { name: /Archive/ }));
      const dialog = await screen.findByRole("dialog");
      expect(
        within(dialog).getByText("Your unsaved changes will be lost."),
      ).toBeInTheDocument();

      await userEvent.click(
        within(dialog).getByRole("button", { name: "Archive" }),
      );

      await waitFor(() =>
        expect(router?.location.pathname).toBe("/data-studio/http-actions"),
      );
      expect(
        screen.queryByText("Discard your changes?"),
      ).not.toBeInTheDocument();
    });
  });
});
