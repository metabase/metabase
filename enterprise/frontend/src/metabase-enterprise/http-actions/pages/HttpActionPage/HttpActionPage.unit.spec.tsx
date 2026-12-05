import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  countRequests,
  getRouteRequestBodies,
  parseRequestBody,
  setupCreateHttpActionEndpoint,
  setupHttpActionsEndpoints,
  setupTestActionEndpoint,
} from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import { delay } from "__support__/utils";
import { reinitialize } from "metabase/plugins";
import type {
  HttpActionDefinition,
  HttpActionDraft,
  HttpActionParameter,
  HttpRequestAction,
} from "metabase-types/api";
import {
  createMockActionProvider,
  createMockActionTestResult,
  createMockDataApp,
  createMockHttpRequestAction,
  createMockHttpRequestSecret,
} from "metabase-types/api/mocks";

import {
  type SetupHttpActionPageOpts,
  pickOption,
  replaceText,
  saveAndGetBody,
  setupHttpActionPage,
} from "./tests/setup";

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

// a key with a dot, which a picked path quotes
const TEST_RESPONSE_BODY =
  '{"data":{"id":"r_1","n":1,"items":[{"sku.code":"A1"}]}}';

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

type SetupOpts = Partial<SetupHttpActionPageOpts> & {
  action?: HttpRequestAction;
};

const RESOLVED = {
  http_action: { request: { method: "POST", url: "https://x.test" } },
  env_defaults: {},
} as const;

function setup({
  action = REQUEST_DISCOUNT,
  initialRoute = `/data-studio/http-actions/${action.id}`,
  apps = [SALES_APP, SUPPORT_APP],
  providers = [createMockActionProvider()],
  resolution = () => RESOLVED,
  ...opts
}: SetupOpts = {}) {
  setupHttpActionsEndpoints([action]);
  return setupHttpActionPage({
    initialRoute,
    apps,
    providers,
    resolution,
    ...opts,
  });
}

/** A resolve that refuses, as the server does, what `getErrors` finds wrong in a parameter at `key`. */
function refuseParameters(
  getErrors: (parameter: HttpActionParameter, key: string) => object,
) {
  return (draft: HttpActionDraft) => {
    const parameters =
      draft.type === "http_action" ? (draft.http_action.parameters ?? []) : [];
    const errors = Object.assign(
      {},
      ...parameters.map((parameter, index) =>
        getErrors(parameter, `http_action.parameters[${index}]`),
      ),
    );
    return Object.keys(errors).length > 0
      ? { status: 400, body: { errors } }
      : RESOLVED;
  };
}

const PUT_ROUTE = `http-action-${REQUEST_DISCOUNT.id}-put`;

function getLastTestBody(): unknown {
  return getRouteRequestBodies("action-test").at(-1);
}

function getResolveCount() {
  return countRequests("POST", "/api/ee/http-action/resolve");
}

function getTextInputs() {
  const inputs = screen.getAllByRole("textbox");
  expect(inputs.length).toBeGreaterThan(0);
  return inputs;
}

async function openParameterDetails(slug: string) {
  await userEvent.click(await screen.findByRole("tab", { name: "Parameters" }));
  await userEvent.click(
    within(screen.getByRole("listitem", { name: slug })).getByRole("button"),
  );
}

async function sendTest() {
  await userEvent.type(
    await screen.findByRole("textbox", { name: /Deal/ }),
    "5",
  );
  await userEvent.click(screen.getByRole("button", { name: /Send/ }));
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

describe("HttpActionPage", () => {
  afterEach(() => {
    reinitialize();
  });

  describe("definition", () => {
    it("sets the body type by the method, and disables it for GET only", async () => {
      setup({ initialRoute: "/data-studio/http-actions/new" });

      await screen.findByLabelText("Body type");
      await pickOption("Method", "GET");
      expect(screen.getByLabelText("Body type")).toHaveValue("None");
      expect(screen.getByLabelText("Body type")).toBeDisabled();

      await pickOption("Method", "DELETE");
      expect(screen.getByLabelText("Body type")).toBeEnabled();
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

    it("completes placeholders in the URL, and the first suggested one on Enter", async () => {
      setup();

      const url = await screen.findByLabelText("URL");
      await replaceText(url, "https://crm.acme.com/{{par");
      await userEvent.click(
        await screen.findByRole("option", { name: "params.deal_id" }),
      );
      expect(url).toHaveValue("https://crm.acme.com/{{params.deal_id}}");

      const header = within(
        screen.getByRole("region", { name: "Headers" }),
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
      fetchMock.modifyRoute(PUT_ROUTE, {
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
      // until the resolve of the changed draft answers
      await waitFor(() =>
        expect(
          within(secrets).queryByText(
            "These placeholders aren't declared in secrets: {{secrets.crm_api_token}}.",
          ),
        ).not.toBeInTheDocument(),
      );
    });

    it("shows a refused save's error about the name while the name is the one it sent, without blocking a save, until a cancel", async () => {
      const message = "An HTTP action named takenName already exists.";
      setup();
      fetchMock.modifyRoute(PUT_ROUTE, {
        response: { status: 400, body: { errors: { name: message } } },
      });

      const name = await screen.findByPlaceholderText("Name");
      await replaceText(name, "takenName");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      expect(await screen.findByText(message)).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();

      await replaceText(name, "freeName");
      expect(screen.queryByText(message)).not.toBeInTheDocument();
      await replaceText(name, "takenName");
      expect(screen.getByText(message)).toBeInTheDocument();

      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
      await replaceText(name, "takenName");
      expect(screen.queryByText(message)).not.toBeInTheDocument();
    });

    it.each([
      {
        key: "http_action.request",
        message: "Only a template uses {{config.*}} placeholders.",
        tab: "Definition",
      },
      {
        key: "http_action.response",
        message: "The response isn't valid.",
        tab: "Response",
      },
    ])(
      "shows an error at $key above the tabs, marks the $tab tab, and doesn't test the draft",
      async ({ key, message, tab }) => {
        setup({
          resolution: () => ({
            status: 400,
            body: { errors: { [key]: message } },
          }),
        });

        await replaceText(
          await screen.findByLabelText("URL"),
          "https://crm.acme.com/deals",
        );

        expect(await screen.findByText(message)).toBeInTheDocument();
        expect(
          within(screen.getByRole("tab", { name: new RegExp(tab) })).getByRole(
            "img",
            { name: "warning icon" },
          ),
        ).toBeInTheDocument();
        await userEvent.click(screen.getByRole("tab", { name: "Test" }));
        await userEvent.type(
          await screen.findByRole("textbox", { name: /Deal/ }),
          "5",
        );
        expect(screen.getByRole("button", { name: /Send/ })).toBeDisabled();
      },
    );

    it("sends an edited definition to the server once, and neither the one the action opens with nor one with only a new name", async () => {
      const url = "https://crm.acme.com/v2/deals/{{params.deal_id}}";
      setup();

      await replaceText(
        await screen.findByPlaceholderText("Name"),
        "requestDiscountV2",
      );
      expect(await screen.findByRole("button", { name: "Save" })).toBeEnabled();
      // longer than the pause in edits the editor waits for before it resolves a draft
      await delay(500);
      expect(getResolveCount()).toBe(0);

      await replaceText(screen.getByLabelText("URL"), url);
      await waitFor(() =>
        expect(getRouteRequestBodies("action-resolve")).toEqual([
          {
            action: {
              type: "http_action",
              http_action: {
                ...REQUEST_DISCOUNT.http_action,
                request: { ...REQUEST_DISCOUNT.http_action.request, url },
              },
            },
          },
        ]),
      );
    });

    it("saves the whole definition, with what the edit doesn't change written back as it's stored", async () => {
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

      await screen.findByLabelText("Method");
      await pickOption("Method", "PATCH");
      await replaceText(
        screen.getByLabelText("URL"),
        "https://crm.acme.com/v2/deals/{{params.deal_id}}",
      );

      expect(await saveAndGetBody(PUT_ROUTE)).toEqual({
        name: action.name,
        http_action: {
          ...action.http_action,
          request: {
            ...action.http_action.request,
            method: "PATCH",
            url: "https://crm.acme.com/v2/deals/{{params.deal_id}}",
          },
        },
      });
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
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

    it("drops a field that is set, saved and then cleared, and writes back what the server stored", async () => {
      setup();
      // as a server that stores an empty query map the save didn't send
      fetchMock.modifyRoute(PUT_ROUTE, {
        response: (call) => {
          // the page saves the whole definition, as the test checks below
          const { http_action } = parseRequestBody(call) as HttpRequestAction;
          const request = { ...http_action.request, query: {} };
          return {
            ...REQUEST_DISCOUNT,
            http_action: { ...http_action, request },
          };
        },
      });
      const saveAndWait = async (httpAction: HttpActionDefinition) => {
        expect(await saveAndGetBody(PUT_ROUTE)).toEqual({
          name: REQUEST_DISCOUNT.name,
          http_action: httpAction,
        });
        expect(
          screen.queryByRole("button", { name: "Save" }),
        ).not.toBeInTheDocument();
      };

      const identity = await screen.findByRole("switch", {
        name: /^Send the user's identity/,
      });
      const timeout = screen.getByRole("textbox", { name: "Timeout" });
      await userEvent.click(identity);
      await userEvent.type(timeout, "5000");
      await saveAndWait({
        ...REQUEST_DISCOUNT.http_action,
        request: {
          ...REQUEST_DISCOUNT.http_action.request,
          timeout_ms: 5000,
          sign_identity: true,
        },
      });

      // a blank value is compared with the values the page opened with, which didn't have these either
      await userEvent.click(identity);
      await userEvent.clear(timeout);
      await saveAndWait({
        ...REQUEST_DISCOUNT.http_action,
        request: { ...REQUEST_DISCOUNT.http_action.request, query: {} },
      });
    });

    it("creates an action and opens it", async () => {
      const { router } = setup({
        initialRoute: "/data-studio/http-actions/new",
      });
      setupCreateHttpActionEndpoint(
        createMockHttpRequestAction({ id: 7, name: "lookupDeal" }),
      );

      await userEvent.type(
        await screen.findByPlaceholderText("Name"),
        "lookupDeal",
      );
      await userEvent.type(
        screen.getByLabelText("URL"),
        "https://crm.acme.com",
      );

      expect(await saveAndGetBody("http-action-post")).toEqual({
        name: "lookupDeal",
        type: "http_action",
        http_action: {
          request: {
            method: "POST",
            url: "https://crm.acme.com",
          },
        },
      });
      await waitFor(() =>
        expect(router?.location.pathname).toBe("/data-studio/http-actions/7"),
      );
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

      expect(await saveAndGetBody(PUT_ROUTE)).toMatchObject({
        http_action: {
          parameters: [
            { slug: "deal_id", type: "integer", required: true },
            { slug: "legacy", type: "string" },
            { slug: "note", type: "string", required: true },
          ],
        },
      });
    });

    it("edits a parameter in its details, and needs a default for a hidden one", async () => {
      setup({
        resolution: refuseParameters((parameter, key) =>
          parameter.hidden && parameter.default === undefined
            ? { [key]: "A hidden parameter needs a default." }
            : {},
        ),
      });

      await openParameterDetails("deal_id");
      await userEvent.click(screen.getByRole("switch", { name: /^Hidden/ }));

      expect(
        await screen.findByText("A hidden parameter needs a default."),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.type(screen.getByLabelText("Default"), "42");
      await waitFor(() =>
        expect(screen.getByRole("button", { name: "Save" })).toBeEnabled(),
      );
      expect(await saveAndGetBody(PUT_ROUTE)).toMatchObject({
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
      });
    });

    it("asks for a number while a number field's text isn't one, without resolving the draft, puts back the stored one on Cancel, takes negative and decimal numbers, and saves a cleared one as none", async () => {
      setup({ action: WITH_INTEGER_DEFAULT });

      await openParameterDetails("deal_id");
      const getDefault = () => screen.getByLabelText("Default");
      const typeMinusOver = (input: HTMLElement) =>
        userEvent.type(input, "-", {
          initialSelectionStart: 0,
          initialSelectionEnd: 1,
        });
      expect(getDefault()).toHaveValue("5");
      await typeMinusOver(getDefault());

      expect(getDefault()).toHaveValue("-");
      expect(screen.getByText("Enter a number.")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      // longer than the pause in edits the editor waits for before it resolves a draft
      await delay(500);
      expect(getResolveCount()).toBe(0);

      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
      expect(getDefault()).toHaveValue("5");
      expect(screen.queryByText("Enter a number.")).not.toBeInTheDocument();

      await typeMinusOver(getDefault());
      await userEvent.type(getDefault(), "5");
      expect(getDefault()).toHaveValue("-5");
      expect(screen.queryByText("Enter a number.")).not.toBeInTheDocument();

      await pickOption("Type", "Number");
      await userEvent.clear(getDefault());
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
      await userEvent.type(screen.getByLabelText("Minimum"), "-2");

      expect(await saveAndGetBody(PUT_ROUTE)).toMatchObject({
        http_action: {
          parameters: [
            {
              slug: "deal_id",
              type: "number",
              default: 0.05,
              min: -2,
              max: 2.5,
            },
          ],
        },
      });
      await userEvent.clear(getDefault());
      const body = await saveAndGetBody(PUT_ROUTE);
      expect(body).toHaveProperty("http_action.parameters.0.max", 2.5);
      expect(body).not.toHaveProperty("http_action.parameters.0.default");
    });

    it("lists in a parameter's details what a resolve refuses under one of its fields' keys, as one of an enum's values", async () => {
      const message = "should be a string";
      setup({
        resolution: refuseParameters((parameter, key) =>
          parameter.type === "enum" ? { [`${key}.values[0]`]: message } : {},
        ),
      });

      await openParameterDetails("legacy");
      await pickOption("Type", "Enum");

      expect(
        await within(screen.getByTestId("http-parameter-details")).findByText(
          message,
        ),
      ).toBeInTheDocument();
    });
  });
  describe("response", () => {
    it("edits, adds and removes result fields as name, path and type", async () => {
      setup({ initialRoute: "/data-studio/http-actions/1/response" });

      const result = await screen.findByRole("region", { name: "Result" });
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
      await userEvent.click(
        within(result).getAllByRole("button", { name: "Remove" })[0],
      );

      expect(await saveAndGetBody(PUT_ROUTE)).toHaveProperty(
        "http_action.response.result",
        { items: { path: "data.items", type: "json" } },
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
      await openParameterDetails("legacy");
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

    it("asks for a name on a row that has a value, and meanwhile doesn't save or send the draft, saying why", async () => {
      setupTestActionEndpoint(TEST_RUN);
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
    it.each([
      {
        apps: [SALES_APP, SUPPORT_APP],
        hrefs: ["/data-studio/apps/sales"],
        noneCount: 0,
      },
      { apps: [SUPPORT_APP], hrefs: [], noneCount: 1 },
    ])(
      "lists the apps that list the action, with links to them, or says there are none: $hrefs",
      async ({ apps, hrefs, noneCount }) => {
        setup({ apps });

        await userEvent.click(
          await screen.findByRole("tab", { name: /Used by/ }),
        );

        expect(
          ["Sales", "Support"]
            .flatMap((name) => screen.queryAllByRole("listitem", { name }))
            .map((link) => link.getAttribute("href")),
        ).toEqual(hrefs);
        expect(
          screen.queryAllByText("No data apps list this action"),
        ).toHaveLength(noneCount);
      },
    );
  });

  describe("archive", () => {
    it("archives from the header menu after a confirmation that lists the apps that will stop opening and says unsaved changes will be lost, without asking to leave", async () => {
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
        within(dialog).getByText("These apps list it and will stop opening:"),
      ).toBeInTheDocument();
      expect(within(dialog).getByText("Sales")).toBeInTheDocument();
      expect(within(dialog).queryByText("Support")).not.toBeInTheDocument();
      expect(
        within(dialog).getByText("Your unsaved changes will be lost."),
      ).toBeInTheDocument();

      await userEvent.click(
        within(dialog).getByRole("button", { name: "Archive" }),
      );

      await waitFor(() =>
        expect(router?.location.pathname).toBe("/data-studio/http-actions"),
      );
      expect(getRouteRequestBodies(PUT_ROUTE)).toEqual([{ archived: true }]);
      expect(
        screen.queryByText("Discard your changes?"),
      ).not.toBeInTheDocument();
    });

    it("shows an archived action with a banner that restores it", async () => {
      setup({
        action: createMockHttpRequestAction({
          ...REQUEST_DISCOUNT,
          archived: true,
          can_write: true,
        }),
      });

      expect(
        await screen.findByText("This HTTP action is archived"),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Delete permanently" }),
      ).toBeInTheDocument();

      await userEvent.click(screen.getByRole("button", { name: "Restore" }));
      const dialog = await screen.findByRole("dialog");
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Restore" }),
      );

      await waitFor(() =>
        expect(getRouteRequestBodies(PUT_ROUTE)).toEqual([{ archived: false }]),
      );
    });

    it("offers no restore or delete on an archived action the user can't change", async () => {
      setup({
        action: createMockHttpRequestAction({
          ...REQUEST_DISCOUNT,
          archived: true,
          can_write: false,
        }),
        isRemoteSyncReadOnly: true,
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
  });
});
