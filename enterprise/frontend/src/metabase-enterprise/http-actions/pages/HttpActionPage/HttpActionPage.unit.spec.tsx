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
import type { HttpRequestAction } from "metabase-types/api";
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

type SetupOpts = Partial<SetupHttpActionPageOpts> & {
  action?: HttpRequestAction;
};

function setup({
  action = REQUEST_DISCOUNT,
  initialRoute = `/data-studio/http-actions/${action.id}`,
  apps = [SALES_APP, SUPPORT_APP],
  providers = [createMockActionProvider()],
  resolution = () => ({
    http_action: { request: { method: "POST", url: "https://x.test" } },
    env_defaults: {},
  }),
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
            headers: { "X-Note": "\\{{as text}}" },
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

    it("shows next to the query what the server refuses in the draft, and adds no parameter for a placeholder there", async () => {
      const query = 'query { issue(id: "{{params.issue_id}}") { title } }';
      const message =
        "The query is sent as written, so it can't hold {{params.issue_id}}. Pass values as $name through variables.";
      setup({
        action: TEAM_NAME,
        resolution: () => ({
          status: 400,
          body: { errors: { "http_action.request.body.query": message } },
        }),
      });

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
      const list = screen.getByRole("list", { name: "Parameters" });
      expect(
        within(list)
          .getAllByRole("listitem")
          .map((item) => item.getAttribute("aria-label")),
      ).toEqual(["team_id"]);
    });

    it("sends an edited definition to the server once, and not the one the action opens with", async () => {
      const query = "query Team($id: String!) {\n  team(id: $id) { key }\n}";
      setup({ action: TEAM_NAME });

      const queryEditor = await screen.findByLabelText("GraphQL query");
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

    it("doesn't send the definition to the server again when only the name changes", async () => {
      setup({ action: TEAM_NAME });

      await replaceText(
        await screen.findByPlaceholderText("Name"),
        "teamTitle",
      );
      expect(await screen.findByRole("button", { name: "Save" })).toBeEnabled();
      // longer than the pause in edits the editor waits for before it resolves a draft
      await delay(500);

      expect(getResolveCount()).toBe(0);
    });

    it("keeps showing what the server refused while it checks the next edit, until a check passes", async () => {
      const message =
        "The query is sent as written, so it can't hold {{params.issue_id}}. Pass values as $name through variables.";
      const refusal = {
        status: 400,
        body: { errors: { "http_action.request.body.query": message } },
      };
      setup({ action: TEAM_NAME, resolution: () => refusal });

      await replaceText(
        await screen.findByLabelText("GraphQL query"),
        'query { issue(id: "{{params.issue_id}}") { title } }',
      );
      const body = screen.getByRole("region", { name: "Body" });
      expect(await within(body).findByText(message)).toBeInTheDocument();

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

      await openParameterDetails("deal_id");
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

      await openParameterDetails("deal_id");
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

    it("asks for a number while an integer default is only a minus sign, and saves a negative one", async () => {
      setup({ action: WITH_INTEGER_DEFAULT });

      await openParameterDetails("deal_id");
      const defaultInput = screen.getByLabelText("Default");
      expect(defaultInput).toHaveValue("5");
      await userEvent.type(defaultInput, "-", {
        initialSelectionStart: 0,
        initialSelectionEnd: 1,
      });

      expect(defaultInput).toHaveValue("-");
      expect(screen.getByText("Enter a number.")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.type(defaultInput, "5");
      expect(defaultInput).toHaveValue("-5");
      expect(screen.queryByText("Enter a number.")).not.toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            parameters: [{ slug: "deal_id", type: "integer", default: -5 }],
          },
        }),
      );
    });

    it("takes decimal and negative numbers, and doesn't ask for a number while a decimal is typed", async () => {
      setup();

      await openParameterDetails("legacy");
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
      await userEvent.type(screen.getByLabelText("Minimum"), "-2");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: {
            parameters: [
              { slug: "deal_id" },
              {
                slug: "legacy",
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

    it("edits a list parameter", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "legacy" })).getByRole(
          "button",
        ),
      );
      await pickOption("Type", "List");
      await pickOption("Item type", "Integer");
      const maximumItems = screen.getByLabelText("Maximum items");
      expect(maximumItems).toHaveAttribute("placeholder", "100");
      await userEvent.type(maximumItems, "5");
      await userEvent.type(
        screen.getByRole("textbox", { name: "Default" }),
        "1{enter}2{enter}",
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

    it("takes a list item with a comma in it", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "legacy" })).getByRole(
          "button",
        ),
      );
      await pickOption("Type", "List");
      await userEvent.type(
        screen.getByRole("textbox", { name: "Default" }),
        "Acme, Inc.{enter}",
      );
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
    });

    it("needs a value for enum items", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "legacy" })).getByRole(
          "button",
        ),
      );
      await pickOption("Type", "List");
      await pickOption("Item type", "Enum");

      const message = "Enum items need at least one value.";
      expect(screen.getByText(message)).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.type(
        screen.getByRole("textbox", { name: "Values" }),
        "gold{enter}",
      );
      await pickOption("Default", "gold");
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

    it("asks for a number when an item limit's text isn't one", async () => {
      setup({ action: WITH_LIST_PARAMETERS });

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "deal_ids" })).getByRole(
          "button",
        ),
      );
      const minimum = screen.getByLabelText("Minimum");
      await userEvent.type(minimum, "-");

      expect(minimum).toHaveValue("-");
      expect(screen.getByText("Enter a number.")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("keeps a default item that isn't a number, and asks for one", async () => {
      setup({ action: WITH_LIST_PARAMETERS });

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "deal_ids" })).getByRole(
          "button",
        ),
      );
      await userEvent.type(
        screen.getByRole("textbox", { name: "Default" }),
        "1{enter}1.5{enter}",
      );

      expect(screen.getByText("1.5")).toBeInTheDocument();
      expect(
        screen.getByText("Item 2: Enter a whole number."),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("defaults a list to an empty list, and to none once its last typed item is removed", async () => {
      setup({ action: WITH_LIST_PARAMETERS });

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "deal_ids" })).getByRole(
          "button",
        ),
      );
      const defaultInput = screen.getByRole("textbox", { name: "Default" });
      const getEmptyList = () =>
        screen.getByRole("checkbox", { name: "Default to an empty list" });
      expect(getEmptyList()).not.toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "No default");

      await userEvent.click(getEmptyList());
      expect(getEmptyList()).toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "Empty list");

      await userEvent.type(defaultInput, "7{enter}");
      expect(
        screen.queryByRole("checkbox", { name: "Default to an empty list" }),
      ).not.toBeInTheDocument();
      await userEvent.type(defaultInput, "{backspace}");
      expect(getEmptyList()).not.toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "No default");

      await userEvent.click(getEmptyList());
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toHaveProperty(
          ["http_action", "parameters", "0"],
          {
            slug: "deal_ids",
            name: "Deals",
            type: "list",
            items: { type: "integer" },
            default: [],
          },
        ),
      );
    });

    it("shows a stored empty-list default, and saves no default once it's unchecked", async () => {
      setup({
        action: createMockHttpRequestAction({
          ...WITH_LIST_PARAMETERS,
          http_action: {
            ...WITH_LIST_PARAMETERS.http_action,
            parameters: [
              {
                slug: "deal_ids",
                name: "Deals",
                type: "list",
                items: { type: "integer" },
                default: [],
              },
              {
                slug: "tiers",
                name: "Tiers",
                type: "list",
                items: { type: "enum", values: ["gold", "silver"] },
              },
            ],
          },
        }),
      });

      await userEvent.click(
        await screen.findByRole("tab", { name: "Parameters" }),
      );
      await userEvent.click(
        within(screen.getByRole("listitem", { name: "deal_ids" })).getByRole(
          "button",
        ),
      );
      const defaultInput = screen.getByRole("textbox", { name: "Default" });
      const emptyList = screen.getByRole("checkbox", {
        name: "Default to an empty list",
      });
      expect(emptyList).toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "Empty list");

      await userEvent.click(emptyList);
      expect(emptyList).not.toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "No default");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toHaveProperty(
          ["http_action", "parameters", "0"],
          {
            slug: "deal_ids",
            name: "Deals",
            type: "list",
            items: { type: "integer" },
          },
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

    it("shows errors as the GraphQL default, and says rows of its own replace it", async () => {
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

      await userEvent.click(
        within(failureWhen).getByRole("button", { name: "Customize" }),
      );
      expect(within(failureWhen).getByLabelText("Condition path")).toHaveValue(
        "errors",
      );
      expect(
        within(failureWhen).queryByText(/Accept partial data/),
      ).not.toBeInTheDocument();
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

    it("goes back to the GraphQL default once the last condition of the action's own is removed", async () => {
      setup({
        action: TEAM_NAME,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
      await userEvent.click(
        within(failureWhen).getByRole("button", { name: "Customize" }),
      );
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
    });

    it("writes an empty failure_when when No failure conditions is chosen, and warns that errors then count as successes", async () => {
      setup({
        action: TEAM_NAME,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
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
      expect(
        within(failureWhen).getByText(
          "A response with errors counts as a success.",
        ),
      ).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() =>
        expect(getLastSaveBody("PUT")).toMatchObject({
          http_action: { response: { failure_when: [] } },
        }),
      );
    });

    it("shows a stored empty failure_when of a GraphQL action with the warning, and puts the default back", async () => {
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

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
      expect(
        within(failureWhen).getByText(
          "A response with errors counts as a success.",
        ),
      ).toBeInTheDocument();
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
        "A GraphQL mutation or subscription can't cache its result. Rename anything else named so.";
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

    it("offers no Clear cache for an unsaved action or one that doesn't cache", async () => {
      setup({
        action: LOOKUP_DEAL,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      await findCacheInput();
      expect(
        screen.queryByRole("button", { name: "Clear cache" }),
      ).not.toBeInTheDocument();
    });

    it("offers no Clear cache for a new action", async () => {
      setup({ initialRoute: "/data-studio/http-actions/new/response" });

      await userEvent.type(await findCacheInput(), "300");
      expect(
        screen.queryByRole("button", { name: "Clear cache" }),
      ).not.toBeInTheDocument();
    });

    it("says nothing of a last clear when the action's payload has no cache_invalidated_at", async () => {
      const { cache_invalidated_at: _, ...withoutInvalidatedAt } =
        CACHED_LOOKUP_DEAL;
      setup({
        action: withoutInvalidatedAt,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      expect(
        await screen.findByRole("button", { name: "Clear cache" }),
      ).toBeInTheDocument();
      expect(screen.queryByText(/Last cleared/)).not.toBeInTheDocument();
    });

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

    it("says that a test always calls the upstream for an action that caches", async () => {
      setup({
        action: CACHED_LOOKUP_DEAL,
        initialRoute: "/data-studio/http-actions/1/test",
      });

      expect(
        await screen.findByText(
          "A test always calls the service, even though the action caches its result.",
        ),
      ).toBeInTheDocument();
    });

    it("says nothing of the cache on the Test tab of an action that doesn't cache", async () => {
      setup({
        action: LOOKUP_DEAL,
        initialRoute: "/data-studio/http-actions/1/test",
      });

      expect(
        await screen.findByRole("button", { name: /Send/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByText(/A test always calls the service/),
      ).not.toBeInTheDocument();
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

    it("sends a list from the Test tab, and leaves out an empty one", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({
        action: WITH_LIST_PARAMETERS,
        initialRoute: "/data-studio/http-actions/1/test",
      });

      const form = await screen.findByRole("region", { name: "Parameters" });
      await userEvent.type(
        within(form).getByLabelText("Deals"),
        "1{enter}2{enter}",
      );
      await userEvent.click(within(form).getByRole("button", { name: /Send/ }));

      await waitFor(() =>
        expect(getLastTestBody()).toEqual({
          action: expect.anything(),
          parameters: { deal_ids: [1, 2] },
        }),
      );

      await pickOption("Tiers", "gold");
      await userEvent.click(within(form).getByRole("button", { name: /Send/ }));

      await waitFor(() =>
        expect(getLastTestBody()).toEqual({
          action: expect.anything(),
          parameters: { deal_ids: [1, 2], tiers: ["gold"] },
        }),
      );
    });

    it("doesn't send while a list item isn't a number", async () => {
      setupTestActionEndpoint(TEST_RUN);
      setup({
        action: WITH_LIST_PARAMETERS,
        initialRoute: "/data-studio/http-actions/1/test",
      });

      const form = await screen.findByRole("region", { name: "Parameters" });
      await userEvent.type(
        within(form).getByLabelText("Deals"),
        "1{enter}abc{enter}",
      );

      expect(
        within(form).getByText("Item 2: Enter a whole number."),
      ).toBeInTheDocument();
      expect(within(form).getByRole("button", { name: /Send/ })).toBeDisabled();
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

    it("names the condition that failed the test", async () => {
      setupTestActionEndpoint(
        createMockActionTestResult({
          response: {
            status: 200,
            headers: {},
            body: '{"ok":false,"error":"channel_not_found"}',
            truncated: false,
          },
          result: undefined,
          error: {
            message: "channel_not_found",
            "error-code": "upstream-rejected",
            "failure-condition": { index: 0, path: "ok" },
          },
        }),
      );
      setup({
        action: WITH_FAILURE_WHEN,
        initialRoute: "/data-studio/http-actions/1/test",
      });

      await sendTest();

      const app = await screen.findByRole("region", {
        name: "What the app gets",
      });
      expect(
        within(app).getByText("Failed: condition 1, ok equals false"),
      ).toBeInTheDocument();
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

    it("disables the GraphQL body and the failure conditions under a read-only remote sync", async () => {
      setup({
        action: createMockHttpRequestAction({
          ...TEAM_NAME,
          http_action: {
            ...TEAM_NAME.http_action,
            response: { failure_when: [{ path: "ok", equals: false }] },
          },
        }),
        isRemoteSyncReadOnly: true,
      });

      expect(await screen.findByLabelText("GraphQL query")).toBeDisabled();
      expect(screen.getByLabelText("GraphQL variables")).toBeDisabled();

      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      const failureWhen = screen.getByRole("region", { name: "Failure when" });
      expect(
        within(failureWhen).getByLabelText("Condition path"),
      ).toBeDisabled();
      expect(
        within(failureWhen).getByLabelText("Condition type"),
      ).toBeDisabled();
      expect(
        within(failureWhen).getByLabelText("Condition value"),
      ).toBeDisabled();
      expect(within(failureWhen).queryAllByRole("button")).toEqual([
        within(failureWhen).getByRole("button", {
          name: "Pick from the last test response",
        }),
      ]);
      expect(
        within(failureWhen).getByRole("button", {
          name: "Pick from the last test response",
        }),
      ).toBeDisabled();
    });

    it("doesn't offer to change a GraphQL default under a read-only remote sync", async () => {
      setup({
        action: TEAM_NAME,
        isRemoteSyncReadOnly: true,
        initialRoute: "/data-studio/http-actions/1/response",
      });

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
      expect(
        within(failureWhen).getByText("errors has a value"),
      ).toBeInTheDocument();
      expect(within(failureWhen).queryAllByRole("button")).toEqual([]);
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
