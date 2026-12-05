import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateHttpActionEndpoint,
  setupHttpActionsEndpoints,
  setupInvalidateHttpActionCacheEndpoint,
  setupTestActionEndpoint,
} from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import { delay } from "__support__/utils";
import { reinitialize } from "metabase/plugins";
import { defer } from "metabase/utils/promise";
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
  getLastRequestBody,
  pickOption,
  replaceText,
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

const WITH_LIST_PARAMETERS = createMockHttpRequestAction({
  ...REQUEST_DISCOUNT,
  http_action: {
    parameters: [
      {
        slug: "deal_ids",
        name: "Deals",
        type: "list",
        items: { type: "integer" },
      },
      {
        slug: "tiers",
        name: "Tiers",
        type: "list",
        items: { type: "enum", values: ["gold", "silver"] },
      },
    ],
    request: {
      method: "POST",
      url: "https://crm.acme.com/deals",
      body: {
        type: "json",
        content: { ids: "{{params.deal_ids}}", tiers: "{{params.tiers}}" },
      },
    },
  },
});

const TEAM_QUERY = "query Team($id: String!) {\n  team(id: $id) { name }\n}";

const TEAM_NAME = createMockHttpRequestAction({
  id: REQUEST_DISCOUNT.id,
  name: "teamName",
  http_action: {
    request: {
      method: "POST",
      url: "https://api.linear.app/graphql",
      body: {
        type: "graphql",
        query: TEAM_QUERY,
        variables: { id: "{{params.team_id}}" },
      },
    },
    response: {
      result: { name: { path: "data.team.name", type: "string" } },
    },
  },
});

const WITH_FAILURE_WHEN = createMockHttpRequestAction({
  ...REQUEST_DISCOUNT,
  http_action: {
    ...REQUEST_DISCOUNT.http_action,
    response: {
      ...REQUEST_DISCOUNT.http_action.response,
      failure_when: [{ path: "ok", equals: false }],
    },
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
  // as the server, a save answers with the action as saved, which the page compares its values with from then on
  fetchMock.modifyRoute(`http-action-${action.id}-put`, {
    response: ({ options }) => ({
      ...action,
      ...JSON.parse(String(options.body)),
    }),
  });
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

function getLastTestBody(): unknown {
  return getLastRequestBody("action-test");
}

function getLastSaveBody(method: "POST" | "PUT"): unknown {
  return getLastRequestBody(
    method === "POST"
      ? "http-action-post"
      : `http-action-${REQUEST_DISCOUNT.id}-put`,
  );
}

function getResolveCount() {
  return fetchMock.callHistory.calls("action-resolve").length;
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

// a read, which can cache its result; it shares the entity id that SALES_APP lists
const LOOKUP_DEAL = createMockHttpRequestAction({
  ...REQUEST_DISCOUNT,
  name: "lookupDeal",
  http_action: {
    parameters: [{ slug: "deal_id", name: "Deal", type: "integer" }],
    request: {
      method: "GET",
      url: "https://crm.acme.com/deals/{{params.deal_id}}",
    },
    response: { result: { id: { path: "data.id", type: "string" } } },
  },
});

const CACHED_LOOKUP_DEAL = createMockHttpRequestAction({
  ...LOOKUP_DEAL,
  http_action: {
    ...LOOKUP_DEAL.http_action,
    response: {
      ...LOOKUP_DEAL.http_action.response,
      cache: { ttl_seconds: 300 },
    },
  },
});

const CREATE_ISSUE = createMockHttpRequestAction({
  ...TEAM_NAME,
  name: "createIssue",
  http_action: {
    request: {
      ...TEAM_NAME.http_action.request,
      body: { type: "graphql", query: "mutation { issueCreate { id } }" },
    },
  },
});

const CACHE_OFF_MESSAGE =
  "Apps that read this action on render (useActionQuery, useActionInfiniteQuery) will get not-cacheable errors until they switch to useAction. To keep it nearly fresh, set 1 second instead.";

async function findCacheInput() {
  return within(await screen.findByRole("region", { name: "Cache" })).getByRole(
    "textbox",
    { name: "Reuse a successful result for" },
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
      // until the resolve of the changed draft answers
      await waitFor(() =>
        expect(
          within(secrets).queryByText(
            "These placeholders aren't declared in secrets: {{secrets.crm_api_token}}.",
          ),
        ).not.toBeInTheDocument(),
      );
    });

    it("shows a refused save's error about the name while the name is the one it sent", async () => {
      const message = "An HTTP action named takenName already exists.";
      setup();
      fetchMock.modifyRoute(`http-action-${REQUEST_DISCOUNT.id}-put`, {
        response: { status: 400, body: { errors: { name: message } } },
      });

      const name = await screen.findByPlaceholderText("Name");
      await replaceText(name, "takenName");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      expect(await screen.findByText(message)).toBeInTheDocument();

      await replaceText(name, "freeName");
      expect(screen.queryByText(message)).not.toBeInTheDocument();
      await replaceText(name, "takenName");
      expect(screen.getByText(message)).toBeInTheDocument();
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
      "shows an error at $key above the tabs, and marks the $tab tab",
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
      },
    );

    it("saves the whole definition, with what the edit doesn't change written back as it's stored", async () => {
      const action = createMockHttpRequestAction({
        id: REQUEST_DISCOUNT.id,
        http_action: {
          parameters: [{ slug: "deal_id", type: "integer", required: false }],
          request: {
            method: "POST",
            url: "https://crm.acme.com/deals/{{params.deal_id}}",
            headers: { "X-Note": "\\{{as text}}" },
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
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toEqual({
          name: action.name,
          http_action: {
            ...action.http_action,
            request: {
              ...action.http_action.request,
              method: "PATCH",
              url: "https://crm.acme.com/v2/deals/{{params.deal_id}}",
            },
          },
        }),
      );
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });

    it("offers GraphQL and saves its query and variables", async () => {
      setup();

      await screen.findByLabelText("Body type");
      await pickOption("Body type", "GraphQL");
      expect(
        within(screen.getByRole("region", { name: "Body" })).getByText(
          /The query is sent as written, .* In the variables, write \\\{\{ for a literal \{\{\.$/,
        ),
      ).toBeInTheDocument();
      await replaceText(
        await screen.findByLabelText("GraphQL query"),
        TEAM_QUERY,
      );
      await replaceText(
        screen.getByLabelText("GraphQL variables"),
        '{"id": "{{params.deal_id}}"}',
      );
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toEqual({
          name: REQUEST_DISCOUNT.name,
          http_action: {
            ...REQUEST_DISCOUNT.http_action,
            request: {
              ...REQUEST_DISCOUNT.http_action.request,
              body: {
                type: "graphql",
                query: TEAM_QUERY,
                variables: { id: "{{params.deal_id}}" },
              },
            },
          },
        }),
      );
    });

    it("shows next to the query what the server refuses, until a check of a later edit passes, and adds no parameter for a placeholder there", async () => {
      const query = 'query { issue(id: "{{params.issue_id}}") { title } }';
      const message =
        "The query is sent as written, so it can't hold {{params.issue_id}}. Pass values as $name through variables.";
      const refusal = {
        status: 400,
        body: { errors: { "http_action.request.body.query": message } },
      };
      setup({ action: TEAM_NAME, resolution: () => refusal });

      await replaceText(await screen.findByLabelText("GraphQL query"), query);
      expect(
        await within(screen.getByRole("region", { name: "Body" })).findByText(
          message,
        ),
      ).toBeInTheDocument();
      expect(getLastRequestBody("action-resolve")).toMatchObject({
        action: {
          type: "http_action",
          http_action: { request: { body: { type: "graphql", query } } },
        },
      });
      await userEvent.click(screen.getByRole("tab", { name: "Parameters" }));
      expect(
        within(screen.getByRole("list", { name: "Parameters" }))
          .getAllByRole("listitem")
          .map((item) => item.getAttribute("aria-label")),
      ).toEqual(["team_id"]);
      await userEvent.click(screen.getByRole("tab", { name: "Definition" }));

      const body = await screen.findByRole("region", { name: "Body" });
      const answer = defer<typeof refusal>();
      fetchMock.modifyRoute("action-resolve", {
        response: () => answer.promise,
      });
      await replaceText(
        screen.getByLabelText("URL"),
        "https://api.linear.app/v2/graphql",
      );
      await waitFor(() => expect(getResolveCount()).toBe(2));
      expect(within(body).getByText(message)).toBeInTheDocument();

      answer.resolve(refusal);
      expect(await within(body).findByText(message)).toBeInTheDocument();

      fetchMock.modifyRoute("action-resolve", {
        response: () => ({
          http_action: TEAM_NAME.http_action,
          env_defaults: {},
        }),
      });
      await replaceText(screen.getByLabelText("GraphQL query"), TEAM_QUERY);
      await waitFor(() =>
        expect(within(body).queryByText(message)).not.toBeInTheDocument(),
      );
      expect(getResolveCount()).toBe(3);
    });

    it("sends an edited definition to the server once, and neither the one the action opens with nor one with only a new name", async () => {
      const query = "query Team($id: String!) {\n  team(id: $id) { key }\n}";
      setup({ action: TEAM_NAME });

      const queryEditor = await screen.findByLabelText("GraphQL query");
      await replaceText(screen.getByPlaceholderText("Name"), "teamTitle");
      expect(await screen.findByRole("button", { name: "Save" })).toBeEnabled();
      // longer than the pause in edits the editor waits for before it resolves a draft
      await delay(500);
      expect(getResolveCount()).toBe(0);

      await replaceText(queryEditor, query);
      await waitFor(() =>
        expect(getLastRequestBody("action-resolve")).toMatchObject({
          action: {
            type: "http_action",
            http_action: { request: { body: { type: "graphql", query } } },
          },
        }),
      );
      expect(getResolveCount()).toBe(1);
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

    it("drops a field that is set, saved and then cleared", async () => {
      setup();
      const saveAndWait = async (httpAction: HttpActionDefinition) => {
        await userEvent.click(screen.getByRole("button", { name: "Save" }));
        await waitFor(() =>
          expect(getLastSaveBody("PUT")).toEqual({
            name: REQUEST_DISCOUNT.name,
            http_action: httpAction,
          }),
        );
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
      await saveAndWait(REQUEST_DISCOUNT.http_action);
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

    it("asks for a number while a number field's text isn't one, puts back the stored one on Cancel, and takes negative and decimal numbers", async () => {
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
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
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
        }),
      );
    });

    it("edits a list parameter: an item with a comma in it, the item type, the maximum items, and a default item that isn't a whole number", async () => {
      setup({
        resolution: refuseParameters((parameter, key) => {
          const index = Array.isArray(parameter.default)
            ? parameter.default.findIndex((item) => !Number.isInteger(item))
            : -1;
          return parameter.type === "list" &&
            parameter.items.type === "integer" &&
            index >= 0
            ? {
                [`${key}.default`]: `Item ${index + 1}: This value must be an integer.`,
              }
            : {};
        }),
      });
      const getDefault = () => screen.getByRole("textbox", { name: "Default" });

      await openParameterDetails("legacy");
      await pickOption("Type", "List");
      await userEvent.type(getDefault(), "Acme, Inc.{enter}");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toHaveProperty(
          ["http_action", "parameters", "1"],
          {
            slug: "legacy",
            type: "list",
            items: { type: "string" },
            default: ["Acme, Inc."],
          },
        ),
      );

      await pickOption("Item type", "Integer");
      const maximumItems = screen.getByLabelText("Maximum items");
      expect(maximumItems).toHaveAttribute("placeholder", "100");
      await userEvent.type(maximumItems, "5");
      await userEvent.type(getDefault(), "1{enter}1.5{enter}");
      expect(screen.getByText("1.5")).toBeInTheDocument();
      expect(
        await screen.findByText("Item 2: This value must be an integer."),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.type(getDefault(), "{backspace}2{enter}");
      await waitFor(() =>
        expect(screen.getByRole("button", { name: "Save" })).toBeEnabled(),
      );
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toHaveProperty(
          ["http_action", "parameters", "1"],
          {
            slug: "legacy",
            type: "list",
            items: { type: "integer" },
            max_items: 5,
            default: [1, 2],
          },
        ),
      );
    });

    it("needs a value for enum items", async () => {
      const message = "should have at least 1 elements";
      setup({
        resolution: refuseParameters((parameter, key) =>
          parameter.type === "list" &&
          parameter.items.type === "enum" &&
          parameter.items.values.length === 0
            ? { [`${key}.items.values`]: message }
            : {},
        ),
      });

      await openParameterDetails("legacy");
      await pickOption("Type", "List");
      await pickOption("Item type", "Enum");

      expect(await screen.findByText(message)).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.type(
        screen.getByRole("textbox", { name: "Values" }),
        "gold{enter}",
      );
      await pickOption("Default", "gold");
      await waitFor(() =>
        expect(screen.getByRole("button", { name: "Save" })).toBeEnabled(),
      );
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      expect(screen.queryByText(message)).not.toBeInTheDocument();
      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toHaveProperty(
          ["http_action", "parameters", "1"],
          {
            slug: "legacy",
            type: "list",
            items: { type: "enum", values: ["gold"] },
            default: ["gold"],
          },
        ),
      );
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

    it("shows a stored empty-list default, and saves no default or an empty list as the checkbox and the typed items say", async () => {
      setup({
        action: createMockHttpRequestAction({
          ...WITH_LIST_PARAMETERS,
          http_action: {
            ...WITH_LIST_PARAMETERS.http_action,
            parameters: WITH_LIST_PARAMETERS.http_action.parameters?.map(
              (parameter) =>
                parameter.slug === "deal_ids" && parameter.type === "list"
                  ? { ...parameter, default: [] }
                  : parameter,
            ),
          },
        }),
      });

      await openParameterDetails("deal_ids");
      const defaultInput = screen.getByRole("textbox", { name: "Default" });
      const getEmptyList = () =>
        screen.getByRole("checkbox", { name: "Default to an empty list" });
      expect(getEmptyList()).toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "Empty list");

      await userEvent.click(getEmptyList());
      expect(getEmptyList()).not.toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "No default");

      await userEvent.type(defaultInput, "7{enter}");
      expect(
        screen.queryByRole("checkbox", { name: "Default to an empty list" }),
      ).not.toBeInTheDocument();
      await userEvent.type(defaultInput, "{backspace}");
      expect(getEmptyList()).not.toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "No default");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      const dealIds = {
        slug: "deal_ids",
        name: "Deals",
        type: "list",
        items: { type: "integer" },
      };
      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toHaveProperty(
          ["http_action", "parameters", "0"],
          dealIds,
        ),
      );

      await userEvent.click(getEmptyList());
      expect(getEmptyList()).toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "Empty list");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toHaveProperty(
          ["http_action", "parameters", "0"],
          { ...dealIds, default: [] },
        ),
      );
    });
  });
  describe("response", () => {
    it("edits result fields as name, path and type", async () => {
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

    it("edits failure_when rows as has a value, equals or is missing or null", async () => {
      setup({
        action: WITH_FAILURE_WHEN,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
      expect(
        within(failureWhen).getByText(
          "A success status still fails when one of these matches.",
        ),
      ).toBeInTheDocument();
      expect(within(failureWhen).getByLabelText("Condition path")).toHaveValue(
        "ok",
      );
      expect(within(failureWhen).getByLabelText("Condition type")).toHaveValue(
        "equals",
      );
      expect(within(failureWhen).getByLabelText("Condition value")).toHaveValue(
        "false",
      );

      const addCondition = within(failureWhen).getByRole("button", {
        name: /Add condition/,
      });
      await userEvent.click(addCondition);
      await userEvent.click(addCondition);
      const paths = within(failureWhen).getAllByLabelText("Condition path");
      await userEvent.type(paths[1], "error");
      await userEvent.type(paths[2], "data");
      expect(
        within(failureWhen).getAllByLabelText("Condition type")[1],
      ).toHaveValue("has a value");
      await userEvent.click(
        within(failureWhen).getAllByLabelText("Condition type")[2],
      );
      await userEvent.click(
        await screen.findByRole("option", { name: "is missing or null" }),
      );
      expect(
        within(failureWhen).getAllByLabelText("Condition value"),
      ).toHaveLength(1);
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            response: {
              failure_when: [
                { path: "ok", equals: false },
                { path: "error" },
                { path: "data", absent: true },
              ],
            },
          },
        }),
      );
    });

    it("refuses an equals that isn't JSON", async () => {
      setup({
        action: WITH_FAILURE_WHEN,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
      const value = within(failureWhen).getByLabelText("Condition value");
      await replaceText(value, "fals");
      expect(
        within(failureWhen).getByText(
          'Enter a JSON value, such as false, 0 or "failed".',
        ),
      ).toBeInTheDocument();

      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("shows errors as the GraphQL default, says rows of its own replace it, and goes back to it once the last row is removed", async () => {
      setup({
        action: TEAM_NAME,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
      expect(
        within(failureWhen).getByText("errors has a value"),
      ).toBeInTheDocument();
      expect(
        within(failureWhen).getByText(
          /Conditions of the action's own replace the default, so they drop the errors check unless they list it/,
        ),
      ).toBeInTheDocument();
      expect(
        within(failureWhen).queryByLabelText("Condition path"),
      ).not.toBeInTheDocument();
      expect(screen.getByLabelText("Error message path")).toHaveAttribute(
        "placeholder",
        "errors[0].message",
      );
      expect(
        within(failureWhen).getByText(/Accept partial data fails only when/),
      ).toBeInTheDocument();

      const customize = () =>
        userEvent.click(
          within(failureWhen).getByRole("button", { name: "Customize" }),
        );
      await customize();
      expect(within(failureWhen).getByLabelText("Condition path")).toHaveValue(
        "errors",
      );
      expect(
        within(failureWhen).queryByText(/Accept partial data/),
      ).not.toBeInTheDocument();

      await userEvent.click(
        within(failureWhen).getByRole("button", { name: "Remove" }),
      );
      expect(
        within(failureWhen).getByText("errors has a value"),
      ).toBeInTheDocument();
      expect(
        within(failureWhen).queryByLabelText("Condition path"),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();

      await customize();
      await userEvent.click(
        within(failureWhen).getByRole("button", { name: /Add condition/ }),
      );
      await userEvent.type(
        within(failureWhen).getAllByLabelText("Condition path")[1],
        "data",
      );
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            response: {
              failure_when: [{ path: "errors" }, { path: "data" }],
            },
          },
        }),
      );
    });

    it("shows a stored empty failure_when of a GraphQL action with the warning, puts the default back, and writes an empty one when No failure conditions is chosen", async () => {
      setup({
        action: createMockHttpRequestAction({
          ...TEAM_NAME,
          http_action: {
            ...TEAM_NAME.http_action,
            response: { ...TEAM_NAME.http_action.response, failure_when: [] },
          },
        }),
        initialRoute: "/data-studio/http-actions/1/response",
      });
      const warning = "A response with errors counts as a success.";

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
      expect(within(failureWhen).getByText(warning)).toBeInTheDocument();
      await userEvent.click(
        within(failureWhen).getByRole("button", {
          name: "Use the GraphQL default",
        }),
      );
      expect(
        within(failureWhen).getByText("errors has a value"),
      ).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toEqual({
          name: TEAM_NAME.name,
          http_action: TEAM_NAME.http_action,
        }),
      );

      await userEvent.click(
        within(failureWhen).getByRole("button", {
          name: "No failure conditions",
        }),
      );
      expect(
        within(failureWhen).getByText(
          "No conditions, not even the GraphQL default. Only the status decides.",
        ),
      ).toBeInTheDocument();
      expect(within(failureWhen).getByText(warning)).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: { response: { failure_when: [] } },
        }),
      );
    });

    it("saves no failure_when once the last condition of an action without a GraphQL body is removed", async () => {
      setup({
        action: WITH_FAILURE_WHEN,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
      await userEvent.click(
        within(failureWhen).getByRole("button", { name: "Remove" }),
      );
      expect(
        within(failureWhen).getByText(
          "No conditions. Only the status decides.",
        ),
      ).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toEqual({
          name: REQUEST_DISCOUNT.name,
          http_action: REQUEST_DISCOUNT.http_action,
        }),
      );
    });

    it("Accept partial data writes data absent and adds an errors result field", async () => {
      setup({
        action: TEAM_NAME,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
      await userEvent.click(
        within(failureWhen).getByRole("button", {
          name: "Accept partial data",
        }),
      );

      expect(within(failureWhen).getByLabelText("Condition path")).toHaveValue(
        "data",
      );
      expect(within(failureWhen).getByLabelText("Condition type")).toHaveValue(
        "is missing or null",
      );
      const result = screen.getByRole("region", { name: "Result" });
      const names = within(result).getAllByLabelText("Field name");
      expect(names).toHaveLength(2);
      expect(names[1]).toHaveValue("errors");
      expect(within(result).getAllByLabelText("Field path")[1]).toHaveValue(
        "errors",
      );
      expect(within(result).getAllByLabelText("Field type")[1]).toHaveValue(
        "JSON",
      );
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            response: {
              failure_when: [{ path: "data", absent: true }],
              result: {
                name: { path: "data.team.name", type: "string" },
                errors: { path: "errors", type: "json" },
              },
            },
          },
        }),
      );
    });
  });

  describe("cache", () => {
    it("saves response.cache.ttl_seconds", async () => {
      setup({
        action: LOOKUP_DEAL,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      await userEvent.type(await findCacheInput(), "300");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toEqual({
          name: LOOKUP_DEAL.name,
          http_action: {
            ...LOOKUP_DEAL.http_action,
            response: {
              ...LOOKUP_DEAL.http_action.response,
              cache: { ttl_seconds: 300 },
            },
          },
        }),
      );
    });

    it("shows under the field what the server says of a cache for a GraphQL mutation", async () => {
      const message =
        "A GraphQL mutation or subscription writes, so it can't cache its result.";
      setup({
        action: CREATE_ISSUE,
        initialRoute: "/data-studio/http-actions/1/response",
        resolution: () => ({
          status: 400,
          body: { errors: { "http_action.response.cache": message } },
        }),
      });

      const input = await findCacheInput();
      expect(input).toBeEnabled();
      await userEvent.type(input, "300");

      expect(
        await within(screen.getByRole("region", { name: "Cache" })).findByText(
          message,
        ),
      ).toBeInTheDocument();
      expect(getLastRequestBody("action-resolve")).toMatchObject({
        action: { http_action: { response: { cache: { ttl_seconds: 300 } } } },
      });
    });

    it("clears the cache after confirming, and shows when", async () => {
      setup({
        action: CACHED_LOOKUP_DEAL,
        initialRoute: "/data-studio/http-actions/1/response",
      });
      setupInvalidateHttpActionCacheEndpoint(
        CACHED_LOOKUP_DEAL.id,
        "2026-12-03T10:00:00Z",
      );

      await userEvent.click(
        await screen.findByRole("button", { name: "Clear cache" }),
      );
      const dialog = await screen.findByRole("dialog");
      expect(
        within(dialog).getByText(
          "Every server drops this action's stored results. The next calls reach the service.",
        ),
      ).toBeInTheDocument();
      expect(
        fetchMock.callHistory.calls("http-action-1-cache-invalidate"),
      ).toHaveLength(0);
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Clear cache" }),
      );

      expect(await screen.findByText("Cache cleared")).toBeInTheDocument();
      expect(
        fetchMock.callHistory.calls("http-action-1-cache-invalidate"),
      ).toHaveLength(1);
      expect(
        await screen.findByText(/^Last cleared .*2026/),
      ).toBeInTheDocument();
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });

    it.each([
      {
        offers:
          "no Clear cache for an action whose saved version doesn't cache",
        action: LOOKUP_DEAL,
        route: "1/response",
        clearButtonCount: 0,
      },
      {
        offers: "no Clear cache for a new action",
        action: undefined,
        route: "new/response",
        clearButtonCount: 0,
      },
      {
        offers:
          "Clear cache without a last clear when the action's payload has no cache_invalidated_at",
        action: { ...CACHED_LOOKUP_DEAL, cache_invalidated_at: undefined },
        route: "1/response",
        clearButtonCount: 1,
      },
    ])(
      "offers $offers, while seconds are typed",
      async ({ action, route, clearButtonCount }) => {
        setup({ action, initialRoute: `/data-studio/http-actions/${route}` });

        await userEvent.type(await findCacheInput(), "300");
        expect(
          screen.queryAllByRole("button", { name: "Clear cache" }),
        ).toHaveLength(clearButtonCount);
        expect(screen.queryByText(/Last cleared/)).not.toBeInTheDocument();
      },
    );

    it("lets an admin clear the cache under a read-only remote sync", async () => {
      setup({
        action: CACHED_LOOKUP_DEAL,
        initialRoute: "/data-studio/http-actions/1/response",
        isRemoteSyncReadOnly: true,
      });

      expect(await findCacheInput()).toBeDisabled();
      expect(screen.getByRole("button", { name: "Clear cache" })).toBeEnabled();
    });

    it("warns before turning the cache off for an action an app lists, and saves once the admin confirms", async () => {
      setup({
        action: CACHED_LOOKUP_DEAL,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      await userEvent.clear(await findCacheInput());
      // the confirmation, which gates the save, is the one place that says it
      expect(
        screen.getByRole("region", { name: "Cache" }),
      ).not.toHaveTextContent(/not-cacheable/);
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      const dialog = await screen.findByRole("dialog");
      expect(dialog).toHaveTextContent(CACHE_OFF_MESSAGE);
      expect(screen.getAllByText("not-cacheable")).toHaveLength(1);
      expect(within(dialog).getByText("Sales")).toBeInTheDocument();
      expect(within(dialog).queryByText("Support")).not.toBeInTheDocument();
      expect(getLastSaveBody("PUT")).toBeUndefined();
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Turn off and save" }),
      );

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toEqual({
          name: LOOKUP_DEAL.name,
          http_action: LOOKUP_DEAL.http_action,
        }),
      );
    });

    it("turns the cache off without a warning when no app lists the action", async () => {
      setup({
        action: CACHED_LOOKUP_DEAL,
        initialRoute: "/data-studio/http-actions/1/response",
        apps: [SUPPORT_APP],
      });

      await userEvent.clear(await findCacheInput());
      expect(screen.queryByText(/not-cacheable/)).not.toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toEqual({
          name: LOOKUP_DEAL.name,
          http_action: LOOKUP_DEAL.http_action,
        }),
      );
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });

    it.each([
      { kind: "caches", action: CACHED_LOOKUP_DEAL, noteCount: 1 },
      { kind: "doesn't cache", action: LOOKUP_DEAL, noteCount: 0 },
    ])(
      "says on the Test tab that a test always calls the service $noteCount times for an action that $kind",
      async ({ action, noteCount }) => {
        setup({ action, initialRoute: "/data-studio/http-actions/1/test" });

        expect(
          await screen.findByRole("button", { name: /Send/ }),
        ).toBeInTheDocument();
        expect(
          screen.queryAllByText(
            "A test always calls the service, even though the action caches its result.",
          ),
        ).toHaveLength(noteCount);
      },
    );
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

    it("names a GraphQL default that failed the test", async () => {
      setupTestActionEndpoint(
        createMockActionTestResult({
          result: undefined,
          error: {
            message: "Team not found",
            "error-code": "upstream-rejected",
            "failure-condition": { index: 0, path: "errors" },
          },
        }),
      );
      setup({
        action: TEAM_NAME,
        initialRoute: "/data-studio/http-actions/1/test",
      });

      await userEvent.type(
        await screen.findByRole("textbox", { name: /Team Id/ }),
        "eng",
      );
      await userEvent.click(screen.getByRole("button", { name: /Send/ }));

      expect(
        await screen.findByText("Failed: condition 1, errors has a value"),
      ).toBeInTheDocument();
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
    it.each([
      {
        failureWhen: "conditions of its own",
        action: createMockHttpRequestAction({
          ...TEAM_NAME,
          http_action: {
            ...TEAM_NAME.http_action,
            response: { failure_when: [{ path: "ok", equals: false }] },
          },
        }),
        conditionInputCount: 3,
        failureWhenButtons: ["Pick from the last test response"],
      },
      {
        failureWhen: "the GraphQL default",
        action: TEAM_NAME,
        conditionInputCount: 0,
        failureWhenButtons: [],
      },
    ])(
      "disables every input under a read-only remote sync, with a banner, no save or archive, and nothing that changes $failureWhen",
      async ({ action, conditionInputCount, failureWhenButtons }) => {
        setup({ action, isRemoteSyncReadOnly: true });

        expect(await screen.findByText("Managed in git")).toBeInTheDocument();
        expect(screen.getByLabelText("URL")).toBeDisabled();
        expect(screen.getByLabelText("Method")).toBeDisabled();
        expect(screen.getByLabelText("Body type")).toBeDisabled();
        expect(await screen.findByLabelText("GraphQL query")).toBeDisabled();
        expect(screen.getByLabelText("GraphQL variables")).toBeDisabled();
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
        const failureWhen = screen.getByRole("region", {
          name: "Failure when",
        });
        const conditionInputs = within(failureWhen).queryAllByLabelText(
          /^Condition (path|type|value)$/,
        );
        expect(conditionInputs).toHaveLength(conditionInputCount);
        conditionInputs.forEach((input) => expect(input).toBeDisabled());
        const buttons = within(failureWhen).queryAllByRole("button");
        expect(
          buttons.map((button) => button.getAttribute("aria-label")),
        ).toEqual(failureWhenButtons);
        buttons.forEach((button) => expect(button).toBeDisabled());
      },
    );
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
            .flatMap((name) => screen.queryAllByRole("link", { name }))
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
      expect(getLastSaveBody("PUT")).toEqual({ archived: true });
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
        expect(getLastSaveBody("PUT")).toEqual({ archived: false }),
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
