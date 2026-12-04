import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateHttpActionEndpoint,
  setupCreateHttpRequestEnvEndpoint,
  setupCreateHttpRequestSecretEndpoint,
  setupHttpActionsEndpoints,
  setupTestActionEndpoint,
} from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import type {
  HttpAction,
  HttpActionProviderDefinition,
  HttpProviderAction,
  HttpRequestAction,
  ResolvedHttpAction,
} from "metabase-types/api";
import {
  createMockActionProvider,
  createMockActionProviderTemplate,
  createMockActionTestResult,
  createMockDataApp,
  createMockHttpProviderAction,
  createMockHttpRequestAction,
  createMockHttpRequestEnv,
  createMockHttpRequestSecret,
} from "metabase-types/api/mocks";

import {
  type SetupHttpActionPageOpts,
  getLastRequestBody,
  pickOption,
  replaceText,
  setupHttpActionPage,
} from "./tests/setup";

// as enterprise/backend/src/metabase_enterprise/http_actions/providers/slack.yaml ships it
const SLACK_PROVIDER = createMockActionProvider({
  id: "slack",
  name: "Slack",
  icon: "slack",
  secrets: [
    {
      slot: "slack_bot_token",
      name: "Slack bot token",
      description:
        "A bot token (xoxb-) with the chat:write scope, from a bot that is a member of the channel",
      allowed_hosts: ["https://slack.com"],
    },
  ],
  env: [
    {
      slot: "slack_api_url",
      name: "Slack API URL",
      description: "The Web API root",
      default: "https://slack.com/api",
    },
  ],
  templates: [
    createMockActionProviderTemplate({
      id: "post_message",
      name: "Post a message",
      description: "Post a message to a channel, or reply in a thread",
      config: [
        {
          slug: "channel",
          name: "Channel ID",
          type: "string",
          required: true,
          description: "The channel's ID, such as C0123456789",
        },
      ],
      parameters: [
        { slug: "text", type: "string", required: true, max_length: 40000 },
        {
          slug: "thread_ts",
          type: "string",
          description: "The ts of the message to reply to",
        },
      ],
      request: {
        method: "POST",
        url: "{{env.slack_api_url}}/chat.postMessage",
        headers: {
          Authorization: "Bearer {{secrets.slack_bot_token}}",
          "Content-Type": "application/json; charset=utf-8",
        },
        body: {
          type: "json",
          content: {
            channel: "{{config.channel}}",
            text: "{{params.text}}",
            thread_ts: "{{params.thread_ts}}",
          },
        },
      },
      response: {
        success_status: [200],
        error_message: "error",
        failure_when: [{ path: "ok", equals: false }],
        result: { ok: "boolean", error: "string", ts: "string" },
      },
    }),
  ],
});

// a test-only provider with what Slack's template doesn't have: a config value in the URL, a number config entry,
// parameters with limits, an enum, and a list
const TRACKER_PROVIDER = createMockActionProvider({
  id: "tracker",
  name: "Tracker",
  icon: "tracker",
  secrets: [
    {
      slot: "tracker_token",
      name: "Tracker token",
      description: "An API token",
      allowed_hosts: ["https://api.tracker.test"],
    },
  ],
  env: [
    {
      slot: "tracker_api_url",
      name: "Tracker API URL",
      description: "The API root",
      default: "https://api.tracker.test/v1",
    },
  ],
  templates: [
    createMockActionProviderTemplate({
      id: "create_ticket",
      name: "Create a ticket",
      description: "Open a ticket in a project",
      config: [
        { slug: "project", name: "Project", type: "string", required: true },
        { slug: "board", name: "Board", type: "integer" },
        { slug: "due", name: "Due", type: "date" },
      ],
      parameters: [
        { slug: "title", type: "string", required: true, max_length: 256 },
        { slug: "priority", type: "integer", min: 0, max: 4 },
        { slug: "kind", type: "enum", values: ["bug", "task", "story"] },
        { slug: "note", type: "string" },
        { slug: "urgent", type: "boolean", default: false },
        {
          slug: "labels",
          type: "list",
          items: { type: "string", max_length: 50 },
          max_items: 20,
        },
      ],
      request: {
        method: "POST",
        url: "{{env.tracker_api_url}}/projects/{{config.project}}/tickets",
        headers: { Authorization: "Bearer {{secrets.tracker_token}}" },
        body: { type: "json", content: { title: "{{params.title}}" } },
      },
      response: { success_status: [201] },
    }),
  ],
});

const PROVIDERS = [SLACK_PROVIDER, TRACKER_PROVIDER];

// the tracker's template with lists that leave limits to the server's caps: integer items with only a minimum, string
// items with no maximum length in a list with no maximum number of items, and a list whose default has no items
const LISTS_PROVIDER = createMockActionProvider({
  ...TRACKER_PROVIDER,
  templates: TRACKER_PROVIDER.templates.map((template) => ({
    ...template,
    parameters: [
      {
        slug: "ticket_ids",
        name: "Tickets",
        type: "list",
        items: { type: "integer", min: 1 },
      },
      { slug: "names", type: "list", items: { type: "string" } },
      {
        slug: "watchers",
        type: "list",
        items: { type: "string" },
        default: [],
      },
    ],
  })),
});

// a test-only provider whose template reads, and caches its result for 5 minutes
const READER_PROVIDER = createMockActionProvider({
  ...TRACKER_PROVIDER,
  templates: [
    createMockActionProviderTemplate({
      id: "list_tickets",
      name: "List tickets",
      description: "List a project's tickets",
      config: [
        { slug: "project", name: "Project", type: "string", required: true },
      ],
      request: {
        method: "GET",
        url: "{{env.tracker_api_url}}/projects/{{config.project}}/tickets",
        headers: { Authorization: "Bearer {{secrets.tracker_token}}" },
      },
      response: { result: { tickets: "json" }, cache: { ttl_seconds: 300 } },
    }),
  ],
});

const LIST_TICKETS = createMockHttpProviderAction({
  id: 2,
  name: "listTickets",
  http_action_provider: {
    template: "tracker/list_tickets",
    config: { project: "web" },
  },
});

const BOARD_APP = createMockDataApp({
  id: 1,
  slug: "board",
  name: "Board",
  allowed_actions: [LIST_TICKETS.entity_id],
});

const POST_UPDATE = createMockHttpProviderAction({
  id: 2,
  name: "postUpdate",
  http_action_provider: {
    template: "slack/post_message",
    config: { channel: "C0123456789" },
  },
});

const FILE_TICKET = createMockHttpProviderAction({
  id: 2,
  name: "fileTicket",
  http_action_provider: {
    template: "tracker/create_ticket",
    config: { project: "web" },
  },
});

/** What the backend resolves a definition of either template to, closely enough for the editor. */
function resolve(definition: HttpActionProviderDefinition): ResolvedHttpAction {
  const isSlack = definition.template === "slack/post_message";
  const envSlot = isSlack ? "slack_api_url" : "tracker_api_url";
  const secretSlot = isSlack ? "slack_bot_token" : "tracker_token";
  const envName = definition.env?.[envSlot] ?? envSlot;
  const secretName = definition.secrets?.[secretSlot] ?? secretSlot;
  const url = isSlack
    ? `{{env.${envName}}}/chat.postMessage`
    : `{{env.${envName}}}/projects/${definition.config?.project}/tickets`;
  return {
    http_action: {
      parameters: [{ slug: "text", type: "string", required: true }],
      secrets: [secretName],
      env: [envName],
      request: {
        method: "POST",
        url,
        headers: { Authorization: `Bearer {{secrets.${secretName}}}` },
      },
      response: { success_status: [200] },
    },
    env_defaults: {
      [envName]: isSlack
        ? "https://slack.com/api"
        : "https://api.tracker.test/v1",
    },
  };
}

type SetupOpts = Omit<Partial<SetupHttpActionPageOpts>, "resolution"> & {
  action?: HttpProviderAction;
  /** What `GET /api/action/:id` answers once the action is detached. */
  detachedAction?: HttpRequestAction;
  /** What `POST /api/ee/http-action/resolve` answers for the definition of a template action. */
  resolution?: (
    definition: HttpActionProviderDefinition,
  ) => ReturnType<SetupHttpActionPageOpts["resolution"]>;
};

function setup({
  action = POST_UPDATE,
  detachedAction,
  initialRoute = `/data-studio/http-actions/${action.id}`,
  providers = PROVIDERS,
  resolution = resolve,
  ...opts
}: SetupOpts = {}) {
  if (detachedAction !== undefined) {
    setupDetachableActionEndpoints(action, detachedAction);
  } else {
    setupHttpActionsEndpoints([action]);
  }
  return setupHttpActionPage({
    initialRoute,
    providers,
    resolution: (draft) => {
      if (draft.type !== "http_action_provider") {
        throw new Error("Only a template action's draft is resolved here");
      }
      return resolution(draft.http_action_provider);
    },
    ...opts,
  });
}

/** `GET /api/action/:id` answers with `action` until a `PUT` detaches it, and with `detachedAction` after. */
function setupDetachableActionEndpoints(
  action: HttpProviderAction,
  detachedAction: HttpRequestAction,
) {
  let current: HttpAction = action;
  fetchMock.get("path:/api/action", ({ url }) => {
    const type = new URL(url).searchParams.get("type");
    return current.type === type ? [current] : [];
  });
  fetchMock.get(`path:/api/action/${action.id}`, () => current);
  fetchMock.put(
    `path:/api/action/${action.id}`,
    () => {
      current = detachedAction;
      return detachedAction;
    },
    { name: `http-action-${action.id}-put` },
  );
}

function getLastSaveBody(): unknown {
  return getLastRequestBody("http-action-2-put");
}

function getResolveCount() {
  return fetchMock.callHistory.calls("action-resolve").length;
}

async function save() {
  await userEvent.click(screen.getByRole("button", { name: "Save" }));
}

async function detach() {
  const findButton = () =>
    screen.getByRole("button", { name: "Detach to HTTP request" });
  // it's enabled once the action is resolved; it's queried on each try, since a node held from an earlier render can
  // be replaced and would never turn enabled
  await waitFor(() => expect(findButton()).toBeEnabled());
  await userEvent.click(findButton());
}

function getRegion(name: string) {
  return screen.getByRole("region", { name });
}

describe("HttpProviderActionPage", () => {
  afterEach(() => {
    reinitialize();
  });

  describe("new from a template", () => {
    it("opens the config form of the template picked from the New menu", async () => {
      const { router } = setup({ initialRoute: "/data-studio/http-actions" });

      await userEvent.click(await screen.findByRole("button", { name: /New/ }));
      await userEvent.click(
        screen.getByRole("menuitem", { name: /From template/ }),
      );
      const dialog = await screen.findByRole("dialog");
      expect(
        within(dialog)
          .getAllByRole("tab")
          .map((tab) => tab.textContent),
      ).toEqual(["Slack", "Tracker"]);
      expect(
        within(dialog).getByText(
          "Post a message to a channel, or reply in a thread",
        ),
      ).toBeInTheDocument();
      await userEvent.click(
        within(dialog).getByRole("link", { name: /Post a message/ }),
      );

      await waitFor(() =>
        expect(router?.location.pathname).toBe(
          "/data-studio/http-actions/new/template/slack/post_message",
        ),
      );
      expect(
        await screen.findByRole("textbox", { name: "Channel ID" }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("textbox", { name: "Channel ID" }),
      ).toHaveAccessibleDescription("The channel's ID, such as C0123456789");
    });

    it("builds the config form from each of the template's config entries", async () => {
      setup({
        initialRoute:
          "/data-studio/http-actions/new/template/tracker/create_ticket",
      });

      const config = await screen.findByRole("region", { name: "Config" });
      expect(
        within(config).getByRole("textbox", { name: "Project" }),
      ).toBeRequired();
      expect(
        within(config).getByRole("textbox", { name: "Board" }),
      ).not.toBeRequired();
    });

    it("says when a template has no config", async () => {
      setup({
        initialRoute:
          "/data-studio/http-actions/new/template/tracker/create_ticket",
        providers: [
          createMockActionProvider({
            ...TRACKER_PROVIDER,
            templates: [
              { ...TRACKER_PROVIDER.templates[0], config: undefined },
            ],
          }),
        ],
      });

      expect(
        await screen.findByText("This template has no config."),
      ).toBeInTheDocument();
    });

    it("creates the action with its name and config, and opens it", async () => {
      const { router } = setup({
        initialRoute:
          "/data-studio/http-actions/new/template/slack/post_message",
      });
      setupCreateHttpActionEndpoint(
        createMockHttpProviderAction({ ...POST_UPDATE, id: 7 }),
      );

      const saveButton = await screen.findByRole("button", { name: "Save" });
      await userEvent.type(screen.getByPlaceholderText("Name"), "postUpdate");
      expect(saveButton).toBeDisabled();
      await userEvent.type(
        screen.getByRole("textbox", { name: "Channel ID" }),
        "C0123456789",
      );
      await userEvent.click(saveButton);

      await waitFor(() =>
        expect(router?.location.pathname).toBe("/data-studio/http-actions/7"),
      );
      expect(getLastRequestBody("http-action-post")).toEqual({
        name: "postUpdate",
        type: "http_action_provider",
        http_action_provider: {
          template: "slack/post_message",
          config: { channel: "C0123456789" },
        },
      });
    });
  });

  describe("definition", () => {
    it("says that an action with an unknown template can't be edited", async () => {
      setup({
        action: createMockHttpProviderAction({
          id: 2,
          http_action_provider: { template: "slack/gone" },
          status: {
            status: "broken",
            reasons: ["The template slack/gone is unknown."],
          },
        }),
      });

      expect(
        await screen.findByText(
          "The template slack/gone is unknown to this Metabase.",
        ),
      ).toBeInTheDocument();
      expect(
        screen.getByText(
          "To fix it, choose a valid template in git, or archive the action.",
        ),
      ).toBeInTheDocument();
      expect(screen.queryByText(/detach/)).not.toBeInTheDocument();
    });

    it("shows the template's provider, name and description", async () => {
      setup();

      const template = await screen.findByRole("region", { name: "Template" });
      expect(within(template).getByText("Slack")).toBeInTheDocument();
      expect(within(template).getByText("Post a message")).toBeInTheDocument();
      expect(
        within(template).getByText(
          "Post a message to a channel, or reply in a thread",
        ),
      ).toBeInTheDocument();
    });

    it("offers to create a missing secret, with the slot's name and origins filled in", async () => {
      setup();
      setupCreateHttpRequestSecretEndpoint(
        createMockHttpRequestSecret({
          name: "slack_bot_token",
          allowed_hosts: ["https://slack.com"],
        }),
      );

      const secrets = await screen.findByRole("region", {
        name: "Secret bindings",
      });
      expect(await within(secrets).findByText("Not set")).toBeInTheDocument();
      await userEvent.click(
        within(secrets).getByRole("button", { name: "Create secret" }),
      );
      const dialog = await screen.findByRole("dialog");
      expect(within(dialog).getByLabelText("Name")).toHaveValue(
        "slack_bot_token",
      );
      expect(within(dialog).getByLabelText("Allowed origins")).toHaveValue(
        "https://slack.com",
      );
      await userEvent.type(within(dialog).getByLabelText("Value"), "xoxb-1");
      expect(within(dialog).getByLabelText("Value")).toHaveValue("xoxb-1");
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Create" }),
      );

      await waitFor(() =>
        expect(getLastRequestBody("http-request-secret-post")).toEqual({
          name: "slack_bot_token",
          value: "xoxb-1",
          allowed_hosts: ["https://slack.com"],
        }),
      );
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    });

    it("binds a secret slot to another secret of this instance", async () => {
      setup({
        secrets: [
          createMockHttpRequestSecret({ id: 3, name: "ops_slack_token" }),
        ],
      });

      await screen.findByRole("region", { name: "Secret bindings" });
      await pickOption("Slack bot token", "ops_slack_token");
      expect(
        within(getRegion("Secret bindings")).getByText("Set"),
      ).toBeInTheDocument();
      await save();

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "postUpdate",
          http_action_provider: {
            ...POST_UPDATE.http_action_provider,
            secrets: { slack_bot_token: "ops_slack_token" },
          },
        }),
      );
    });

    it("shows the variable a slot reads, collapsed, with the default when this instance hasn't set it", async () => {
      setup();

      const variables = await screen.findByRole("region", {
        name: "Variable bindings",
      });
      expect(
        await within(variables).findByText("slack.com/api (default)"),
      ).toBeInTheDocument();
      expect(within(variables).getByText("slack_api_url")).toBeInTheDocument();
      expect(within(variables).queryByRole("textbox")).not.toBeInTheDocument();
    });

    it("shows the value this instance has set for a slot's variable", async () => {
      setup({
        envs: [
          createMockHttpRequestEnv({
            name: "slack_api_url",
            value: "http://localhost:4600/slack",
          }),
        ],
      });

      const variables = await screen.findByRole("region", {
        name: "Variable bindings",
      });
      expect(
        await within(variables).findByText("localhost:4600/slack"),
      ).toBeInTheDocument();
      expect(
        within(variables).queryByText(/\(default\)/),
      ).not.toBeInTheDocument();
    });

    it("binds a variable slot to another variable", async () => {
      setup({
        envs: [
          createMockHttpRequestEnv({
            name: "ops_slack_api_url",
            value: "https://slack.ops.test/api",
          }),
        ],
      });

      const variables = await screen.findByRole("region", {
        name: "Variable bindings",
      });
      await userEvent.click(
        within(variables).getByRole("button", { name: "Use another variable" }),
      );
      await pickOption("Slack API URL", "ops_slack_api_url");
      expect(
        within(variables).getByText("slack.ops.test/api"),
      ).toBeInTheDocument();
      await save();

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "postUpdate",
          http_action_provider: {
            ...POST_UPDATE.http_action_provider,
            env: { slack_api_url: "ops_slack_api_url" },
          },
        }),
      );
    });

    it("shows the resolved request, read-only, and resolves it again after a config edit", async () => {
      setup({ action: FILE_TICKET });

      const resolved = await screen.findByRole("region", {
        name: "Resolved request",
      });
      const url = await within(resolved).findByDisplayValue(
        "{{env.tracker_api_url}}/projects/web/tickets",
      );
      expect(url).toBeDisabled();
      await replaceText(
        screen.getByRole("textbox", { name: "Project" }),
        "ops",
      );

      expect(
        await within(resolved).findByDisplayValue(
          "{{env.tracker_api_url}}/projects/ops/tickets",
        ),
      ).toBeInTheDocument();
      expect(getLastRequestBody("action-resolve")).toEqual({
        action: {
          type: "http_action_provider",
          http_action_provider: {
            template: "tracker/create_ticket",
            config: { project: "ops" },
          },
        },
      });
    });

    it("shows the template's default for a variable of the resolved request that isn't set", async () => {
      setup({ action: FILE_TICKET });

      const resolved = await screen.findByRole("region", {
        name: "Resolved request",
      });
      const variable = await within(resolved).findByRole("listitem", {
        name: "tracker_api_url",
      });
      expect(
        await within(variable).findByText("Default: api.tracker.test/v1"),
      ).toBeInTheDocument();
      expect(within(variable).queryByText("Not set")).not.toBeInTheDocument();
    });

    it("shows the template's failure conditions, read-only", async () => {
      setup();

      const failureWhen = await screen.findByRole("region", {
        name: "Failure when",
      });
      expect(
        within(failureWhen).getByText("ok equals false"),
      ).toBeInTheDocument();
      expect(within(failureWhen).queryAllByRole("textbox")).toEqual([]);
      expect(within(failureWhen).queryAllByRole("button")).toEqual([]);
    });

    it("shows a GraphQL body of the resolved request, read-only", async () => {
      const query = "query { viewer { id } }";
      setup({
        action: FILE_TICKET,
        resolution: (definition) => {
          const resolved = resolve(definition);
          return {
            ...resolved,
            http_action: {
              ...resolved.http_action,
              request: {
                ...resolved.http_action.request,
                body: {
                  type: "graphql",
                  query,
                  variables: { title: "{{params.text}}" },
                },
              },
            },
          };
        },
      });

      const resolved = await screen.findByRole("region", {
        name: "Resolved request",
      });
      const queryEditor =
        await within(resolved).findByLabelText("GraphQL query");
      expect(queryEditor).toHaveValue(query);
      expect(queryEditor).toBeDisabled();
      expect(
        within(resolved).getByLabelText("GraphQL variables"),
      ).toBeDisabled();
    });

    it("waits for typing to stop before resolving again", async () => {
      setup({ action: FILE_TICKET });

      await screen.findByDisplayValue(
        "{{env.tracker_api_url}}/projects/web/tickets",
      );
      const resolveCount = getResolveCount();
      await userEvent.type(
        screen.getByRole("textbox", { name: "Project" }),
        "-app",
      );

      expect(
        await screen.findByDisplayValue(
          "{{env.tracker_api_url}}/projects/web-app/tickets",
        ),
      ).toBeInTheDocument();
      expect(getResolveCount()).toBe(resolveCount + 1);
    });

    it("narrows the template's parameters", async () => {
      setup({ action: FILE_TICKET });

      const title = await screen.findByRole("region", { name: "Title" });
      expect(
        within(title).getByRole("switch", { name: "Required" }),
      ).toBeDisabled();
      expect(
        within(title).getByRole("textbox", { name: "Maximum length" }),
      ).toHaveAttribute("placeholder", "256");
      await userEvent.type(
        within(title).getByRole("textbox", { name: "Maximum length" }),
        "120",
      );
      const priority = getRegion("Priority");
      await userEvent.click(
        within(priority).getByRole("switch", { name: "Required" }),
      );
      await userEvent.type(
        within(priority).getByRole("textbox", { name: "Maximum" }),
        "3",
      );
      const note = getRegion("Note");
      await userEvent.click(
        within(note).getByRole("switch", { name: "Hidden" }),
      );
      await userEvent.type(
        within(note).getByRole("textbox", { name: "Default" }),
        "Filed from the app",
      );
      await save();

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "fileTicket",
          http_action_provider: {
            ...FILE_TICKET.http_action_provider,
            parameters: {
              title: { max_length: 120 },
              priority: { required: true, max: 3 },
              note: { hidden: true, default: "Filed from the app" },
            },
          },
        }),
      );
    });

    it("shows the template's value of each setting the action changed, and resets a parameter to the template", async () => {
      setup({
        action: createMockHttpProviderAction({
          id: 2,
          name: "fileTicket",
          http_action_provider: {
            template: "tracker/create_ticket",
            config: { project: "web" },
            parameters: {
              priority: { required: true, max: 3, default: 2 },
              kind: { values: ["bug"] },
              note: { max_length: 500 },
              urgent: { hidden: true, default: true },
            },
          },
        }),
      });

      const priority = await screen.findByRole("region", { name: "Priority" });
      expect(
        within(priority).getByText("Template: not required"),
      ).toBeInTheDocument();
      expect(within(priority).getByText("Template: 4")).toBeInTheDocument();
      expect(within(priority).getByText("Template: none")).toBeInTheDocument();
      expect(
        within(getRegion("Kind")).getByText("Template: bug, task, story"),
      ).toBeInTheDocument();
      const urgent = getRegion("Urgent");
      expect(
        within(urgent).getByText("Template: not hidden"),
      ).toBeInTheDocument();
      expect(within(urgent).getByText("Template: False")).toBeInTheDocument();
      expect(
        within(getRegion("Note")).getByText("Template: 65536"),
      ).toBeInTheDocument();
      const title = getRegion("Title");
      expect(within(title).queryByText(/^Template:/)).not.toBeInTheDocument();
      expect(
        within(title).queryByRole("button", { name: "Reset to template" }),
      ).not.toBeInTheDocument();

      await userEvent.click(
        within(priority).getByRole("button", { name: "Reset to template" }),
      );
      expect(
        within(priority).queryByText(/^Template:/),
      ).not.toBeInTheDocument();
      expect(
        within(priority).getByRole("switch", { name: "Required" }),
      ).not.toBeChecked();
      await save();

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "fileTicket",
          http_action_provider: {
            template: "tracker/create_ticket",
            config: { project: "web" },
            parameters: {
              kind: { values: ["bug"] },
              note: { max_length: 500 },
              urgent: { hidden: true, default: true },
            },
          },
        }),
      );
    });

    it("keeps some of an enum parameter's values", async () => {
      setup({ action: FILE_TICKET });

      const kind = await screen.findByRole("region", { name: "Kind" });
      await userEvent.click(
        within(kind).getByRole("textbox", { name: "Values" }),
      );
      await userEvent.click(await screen.findByRole("option", { name: "bug" }));
      await userEvent.click(
        await screen.findByRole("option", { name: "task" }),
      );
      await save();

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "fileTicket",
          http_action_provider: {
            ...FILE_TICKET.http_action_provider,
            parameters: { kind: { values: ["bug", "task"] } },
          },
        }),
      );
    });

    it("shows a template's list parameter with the type of its items, which the action can't change", async () => {
      setup({ action: FILE_TICKET });

      const labels = await screen.findByRole("region", { name: "Labels" });
      expect(within(labels).getByText("List of String")).toBeInTheDocument();
      expect(
        within(labels).queryByLabelText("Item type"),
      ).not.toBeInTheDocument();
    });

    it("narrows a list parameter", async () => {
      setup({ action: FILE_TICKET });

      const labels = await screen.findByRole("region", { name: "Labels" });
      const maximumItems = within(labels).getByRole("textbox", {
        name: "Maximum items",
      });
      const maximumLength = within(labels).getByRole("textbox", {
        name: "Maximum length",
      });
      expect(maximumItems).toHaveAttribute("placeholder", "20");
      expect(maximumLength).toHaveAttribute("placeholder", "50");
      await userEvent.type(maximumItems, "10");
      await userEvent.type(maximumLength, "10");
      await save();

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "fileTicket",
          http_action_provider: {
            ...FILE_TICKET.http_action_provider,
            parameters: {
              labels: { max_items: 10, items: { max_length: 10 } },
            },
          },
        }),
      );
      expect(maximumItems).toHaveAccessibleDescription("Template: 20");
      expect(maximumLength).toHaveAccessibleDescription("Template: 50");

      await userEvent.click(
        within(labels).getByRole("button", { name: "Reset to template" }),
      );
      expect(within(labels).queryByText(/^Template:/)).not.toBeInTheDocument();
      expect(maximumItems).toHaveValue("");
      expect(maximumLength).toHaveValue("");
    });

    it("shows the server's caps as the template's value of a list's limits that the template doesn't set", async () => {
      setup({
        action: createMockHttpProviderAction({
          ...FILE_TICKET,
          http_action_provider: {
            ...FILE_TICKET.http_action_provider,
            parameters: { names: { max_items: 10, items: { max_length: 20 } } },
          },
        }),
        providers: [LISTS_PROVIDER],
      });

      const names = await screen.findByRole("region", { name: "Names" });
      expect(
        within(names).getByRole("textbox", { name: "Maximum items" }),
      ).toHaveAccessibleDescription("Template: 100");
      expect(
        within(names).getByRole("textbox", { name: "Maximum length" }),
      ).toHaveAccessibleDescription("Template: 65536");
    });

    it("shows the template's limits of a list's number items, and none for one it doesn't set", async () => {
      setup({
        action: createMockHttpProviderAction({
          ...FILE_TICKET,
          http_action_provider: {
            ...FILE_TICKET.http_action_provider,
            parameters: { ticket_ids: { items: { min: 2, max: 10 } } },
          },
        }),
        providers: [LISTS_PROVIDER],
      });

      const tickets = await screen.findByRole("region", { name: "Tickets" });
      expect(
        within(tickets).getByRole("textbox", { name: "Minimum" }),
      ).toHaveAccessibleDescription("Template: 1");
      expect(
        within(tickets).getByRole("textbox", { name: "Maximum" }),
      ).toHaveAccessibleDescription("Template: none");
    });

    it("sets a list parameter's default and raises its minimum number of items", async () => {
      setup({ action: FILE_TICKET });

      const labels = await screen.findByRole("region", { name: "Labels" });
      const minimumItems = within(labels).getByRole("textbox", {
        name: "Minimum items",
      });
      const defaultInput = within(labels).getByRole("textbox", {
        name: "Default",
      });
      expect(minimumItems).toHaveAttribute("placeholder", "No minimum");
      await userEvent.type(minimumItems, "1");
      await userEvent.type(defaultInput, "bug{enter}ui{enter}");
      expect(minimumItems).toHaveAccessibleDescription("Template: none");
      expect(defaultInput).toHaveAccessibleDescription("Template: none");
      await save();

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "fileTicket",
          http_action_provider: {
            ...FILE_TICKET.http_action_provider,
            parameters: { labels: { min_items: 1, default: ["bug", "ui"] } },
          },
        }),
      );
    });

    it("keeps some of the values of a list's enum items", async () => {
      setup({
        action: FILE_TICKET,
        providers: [
          createMockActionProvider({
            ...TRACKER_PROVIDER,
            templates: TRACKER_PROVIDER.templates.map((template) => ({
              ...template,
              parameters: [
                {
                  slug: "tags",
                  type: "list",
                  items: { type: "enum", values: ["red", "green", "blue"] },
                },
              ],
            })),
          }),
        ],
      });

      const tags = await screen.findByRole("region", { name: "Tags" });
      expect(within(tags).getByText("List of Enum")).toBeInTheDocument();
      await userEvent.click(
        within(tags).getByRole("textbox", { name: "Values" }),
      );
      await userEvent.click(await screen.findByRole("option", { name: "red" }));
      await userEvent.click(
        await screen.findByRole("option", { name: "blue" }),
      );
      expect(
        within(tags).getByText("Template: red, green, blue"),
      ).toBeInTheDocument();
      await save();

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "fileTicket",
          http_action_provider: {
            ...FILE_TICKET.http_action_provider,
            parameters: { tags: { items: { values: ["red", "blue"] } } },
          },
        }),
      );
    });

    it("asks for a number when an item limit's text isn't one", async () => {
      setup({ action: FILE_TICKET });

      const labels = await screen.findByRole("region", { name: "Labels" });
      const maximumLength = within(labels).getByRole("textbox", {
        name: "Maximum length",
      });
      await userEvent.type(maximumLength, "-");

      expect(maximumLength).toHaveValue("-");
      expect(within(labels).getByText("Enter a number.")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("keeps a list default item that isn't of the template's item type, and asks for one", async () => {
      setup({ action: FILE_TICKET, providers: [LISTS_PROVIDER] });

      const tickets = await screen.findByRole("region", { name: "Tickets" });
      const defaultInput = within(tickets).getByRole("textbox", {
        name: "Default",
      });
      await userEvent.type(defaultInput, "1{enter}1.5{enter}");

      expect(within(tickets).getByText("1.5")).toBeInTheDocument();
      expect(defaultInput).toHaveAccessibleDescription(
        expect.stringContaining("Item 2: Enter a whole number."),
      );
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("shows a template's list default of no items as an empty list", async () => {
      setup({ action: FILE_TICKET, providers: [LISTS_PROVIDER] });

      const watchers = await screen.findByRole("region", { name: "Watchers" });
      const defaultInput = within(watchers).getByRole("textbox", {
        name: "Default",
      });
      expect(defaultInput).toHaveAttribute("placeholder", "Empty list");
      expect(
        within(watchers).queryByRole("checkbox", {
          name: "Default to an empty list",
        }),
      ).not.toBeInTheDocument();

      await userEvent.type(defaultInput, "ann{enter}");
      expect(defaultInput).toHaveAccessibleDescription("Template: empty list");
    });

    it("defaults a template's list without a default to an empty list, until it's reset to the template", async () => {
      setup({ action: FILE_TICKET, providers: [LISTS_PROVIDER] });

      const names = await screen.findByRole("region", { name: "Names" });
      const defaultInput = within(names).getByRole("textbox", {
        name: "Default",
      });
      const emptyList = within(names).getByRole("checkbox", {
        name: "Default to an empty list",
      });
      expect(emptyList).not.toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "No default");

      await userEvent.click(emptyList);
      expect(emptyList).toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "Empty list");
      expect(defaultInput).toHaveAccessibleDescription("Template: none");
      await save();

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "fileTicket",
          http_action_provider: {
            ...FILE_TICKET.http_action_provider,
            parameters: { names: { default: [] } },
          },
        }),
      );

      await userEvent.click(
        within(names).getByRole("button", { name: "Reset to template" }),
      );
      expect(emptyList).not.toBeChecked();
      expect(defaultInput).toHaveAttribute("placeholder", "No default");
    });

    it("shows what a resolve refuses next to the parameter it's about", async () => {
      const message = "max_length can only lower the template's 256.";
      setup({
        action: FILE_TICKET,
        resolution: (definition) =>
          definition.parameters?.title?.max_length === 1000
            ? {
                status: 400,
                body: {
                  errors: { "http_action_provider.parameters.title": message },
                },
              }
            : resolve(definition),
      });

      const title = await screen.findByRole("region", { name: "Title" });
      await userEvent.type(
        within(title).getByRole("textbox", { name: "Maximum length" }),
        "1000",
      );

      expect(await within(title).findByText(message)).toBeInTheDocument();
    });

    it("shows what a resolve refuses about a list's minimum number of items at its input", async () => {
      const message = "min_items can't be more than max_items.";
      setup({
        action: FILE_TICKET,
        resolution: (definition) =>
          definition.parameters?.labels?.min_items === 30
            ? {
                status: 400,
                body: {
                  errors: {
                    "http_action_provider.parameters.labels.min_items": message,
                  },
                },
              }
            : resolve(definition),
      });

      const labels = await screen.findByRole("region", { name: "Labels" });
      const minimumItems = within(labels).getByRole("textbox", {
        name: "Minimum items",
      });
      await userEvent.type(minimumItems, "30");

      await waitFor(() =>
        expect(minimumItems).toHaveAccessibleDescription(
          expect.stringContaining(message),
        ),
      );
      expect(within(labels).getAllByText(message)).toHaveLength(1);
    });

    it("writes back what an edit doesn't change as it's stored", async () => {
      const action = createMockHttpProviderAction({
        ...FILE_TICKET,
        http_action_provider: {
          template: "tracker/create_ticket",
          config: { project: "web", board: 7 },
          secrets: {},
          env: { tracker_api_url: "tracker_api_url" },
          parameters: { note: {}, title: { max_length: 120 } },
          timeout_ms: 5000,
          sign_identity: false,
        },
      });
      setup({ action });

      await replaceText(
        await screen.findByRole("textbox", { name: "Project" }),
        "ops",
      );
      await save();

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "fileTicket",
          http_action_provider: {
            ...action.http_action_provider,
            config: { project: "ops", board: 7 },
          },
        }),
      );
    });

    it("isn't dirty once an edit is undone", async () => {
      setup({
        action: createMockHttpProviderAction({
          ...FILE_TICKET,
          http_action_provider: {
            template: "tracker/create_ticket",
            config: { project: "web" },
            parameters: {},
          },
        }),
      });

      const title = await screen.findByRole("region", { name: "Title" });
      const maxLength = within(title).getByRole("textbox", {
        name: "Maximum length",
      });
      await userEvent.type(maxLength, "120");
      expect(screen.getByRole("button", { name: "Save" })).toBeInTheDocument();
      await userEvent.clear(maxLength);

      await waitFor(() =>
        expect(
          screen.queryByRole("button", { name: "Save" }),
        ).not.toBeInTheDocument(),
      );
    });

    it("asks for a number when a number config entry's text isn't one", async () => {
      setup({ action: FILE_TICKET });

      await userEvent.type(
        await screen.findByRole("textbox", { name: "Board" }),
        "-",
      );

      expect(
        screen.getByRole("textbox", { name: "Board" }),
      ).toHaveAccessibleDescription(expect.stringContaining("Enter a number."));
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("hides another variable again once it's chosen", async () => {
      setup();

      const variables = await screen.findByRole("region", {
        name: "Variable bindings",
      });
      await userEvent.click(
        within(variables).getByRole("button", { name: "Use another variable" }),
      );
      expect(screen.getByLabelText("Slack API URL")).toBeInTheDocument();
      await userEvent.click(
        within(variables).getByRole("button", { name: "Done" }),
      );

      expect(screen.queryByLabelText("Slack API URL")).not.toBeInTheDocument();
      expect(
        within(variables).getByRole("button", { name: "Use another variable" }),
      ).toBeInTheDocument();
    });

    it("says how to write a date config value", async () => {
      setup({ action: FILE_TICKET });

      expect(
        await screen.findByRole("textbox", { name: "Due" }),
      ).toHaveAccessibleDescription("As an ISO 8601 date: 2026-01-31.");
    });

    it("says what an empty limit means, and shows each parameter's type", async () => {
      setup({ action: FILE_TICKET });

      const note = await screen.findByRole("region", { name: "Note" });
      expect(within(note).getByText("String")).toBeInTheDocument();
      const noteMaxLength = within(note).getByRole("textbox", {
        name: "Maximum length",
      });
      expect(noteMaxLength).toHaveAttribute("placeholder", "65536");
      expect(noteMaxLength).not.toHaveAccessibleDescription();
      const titleMaxLength = within(getRegion("Title")).getByRole("textbox", {
        name: "Maximum length",
      });
      expect(titleMaxLength).toHaveAttribute("placeholder", "256");
      expect(titleMaxLength).not.toHaveAccessibleDescription();
      expect(within(getRegion("Kind")).getByText("Enum")).toBeInTheDocument();
    });

    it("keeps the last resolved request, marked as out of date, when a resolve is refused", async () => {
      const message = "Only literals and {{env.*}} placeholders can be here.";
      setup({
        action: FILE_TICKET,
        resolution: (definition) =>
          definition.config?.project === "{{secrets.x}}"
            ? {
                status: 400,
                body: {
                  errors: { "http_action_provider.config.project": message },
                },
              }
            : resolve(definition),
      });

      const resolved = await screen.findByRole("region", {
        name: "Resolved request",
      });
      await within(resolved).findByDisplayValue(
        "{{env.tracker_api_url}}/projects/web/tickets",
      );
      expect(
        within(resolved).queryByText(
          "This request is from before your latest changes.",
        ),
      ).not.toBeInTheDocument();
      await replaceText(
        screen.getByRole("textbox", { name: "Project" }),
        "{{secrets.x}}",
      );

      await waitFor(() =>
        expect(
          screen.getByRole("textbox", { name: "Project" }),
        ).toHaveAccessibleDescription(expect.stringContaining(message)),
      );
      expect(
        within(resolved).getByText(
          "This request is from before your latest changes.",
        ),
      ).toBeInTheDocument();
      expect(
        within(resolved).getByDisplayValue(
          "{{env.tracker_api_url}}/projects/web/tickets",
        ),
      ).toBeInTheDocument();
    });

    it("says why a new action's request isn't resolved yet, without offering a detach", async () => {
      setup({
        initialRoute:
          "/data-studio/http-actions/new/template/slack/post_message",
      });

      const resolved = await screen.findByRole("region", {
        name: "Resolved request",
      });
      expect(
        within(resolved).getByText(
          "The request can't be resolved yet: Channel ID needs a value.",
        ),
      ).toBeInTheDocument();
      expect(within(resolved).queryByText(/Detach/)).not.toBeInTheDocument();
    });

    it("says that an action whose request couldn't be resolved can't be detached", async () => {
      setup({
        resolution: () => ({ status: 500, body: { message: "Boom" } }),
      });

      expect(
        await screen.findByText(
          "The request couldn't be resolved, so the action can't be detached.",
        ),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Detach to HTTP request" }),
      ).toBeDisabled();
    });

    it("offers variables in a text config value but not in a date, which the backend refuses", async () => {
      setup({
        action: FILE_TICKET,
        envs: [createMockHttpRequestEnv({ name: "tracker_project" })],
      });

      const project = await screen.findByRole("textbox", { name: "Project" });
      await replaceText(project, "{{env.");
      await userEvent.click(
        await screen.findByRole("option", { name: "env.tracker_project" }),
      );
      expect(project).toHaveValue("{{env.tracker_project}}");

      const due = screen.getByRole("textbox", { name: "Due" });
      await replaceText(due, "{{env.");
      expect(
        screen.queryByRole("option", { name: "env.tracker_project" }),
      ).not.toBeInTheDocument();
      expect(
        screen.getByText(
          "Fixed when the action is defined. A text entry can use a variable, as {{env.name}}; a date or a number can't.",
        ),
      ).toBeInTheDocument();
    });

    it("starts a new secret empty each time it's created", async () => {
      setup();

      await userEvent.click(
        await screen.findByRole("button", { name: "Create secret" }),
      );
      const dialog = await screen.findByRole("dialog");
      await userEvent.type(within(dialog).getByLabelText("Value"), "xoxb-1");
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Cancel" }),
      );
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Create secret" }),
      );

      expect(
        within(await screen.findByRole("dialog")).getByLabelText("Value"),
      ).toHaveValue("");
    });
  });

  describe("detach", () => {
    const DETACHED = createMockHttpRequestAction({
      id: 2,
      name: "postUpdate",
      http_action: resolve(POST_UPDATE.http_action_provider).http_action,
    });

    it("turns the action into an HTTP request with the resolved definition, after a confirmation", async () => {
      setup({
        detachedAction: DETACHED,
        envs: [
          createMockHttpRequestEnv({
            name: "slack_api_url",
            value: "https://slack.com/api",
          }),
        ],
      });

      await detach();
      const dialog = await screen.findByRole("dialog");
      expect(within(dialog).queryByRole("checkbox")).not.toBeInTheDocument();
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Detach" }),
      );

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          type: "http_action",
          http_action: resolve(POST_UPDATE.http_action_provider).http_action,
          http_action_provider: null,
        }),
      );
      // the template's resolved request has a Method too, read-only, until the detached action is read back
      await waitFor(() =>
        expect(screen.getByLabelText("Method")).toBeEnabled(),
      );
      expect(screen.getByLabelText("URL")).toHaveValue(
        "{{env.slack_api_url}}/chat.postMessage",
      );
      expect(fetchMock.callHistory.called("http-request-env-post")).toBe(false);
    });

    it("lists the variables whose default applies, and creates them with their defaults", async () => {
      setup({ detachedAction: DETACHED });
      setupCreateHttpRequestEnvEndpoint(
        createMockHttpRequestEnv({
          name: "slack_api_url",
          value: "https://slack.com/api",
        }),
      );

      await detach();
      const dialog = await screen.findByRole("dialog");
      expect(within(dialog).getByText("slack_api_url")).toBeInTheDocument();
      expect(
        within(dialog).getByText("https://slack.com/api"),
      ).toBeInTheDocument();
      expect(
        within(dialog).getByRole("checkbox", {
          name: "Create them with these values",
        }),
      ).toBeChecked();
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Detach" }),
      );

      await waitFor(() =>
        expect(getLastRequestBody("http-request-env-post")).toEqual({
          name: "slack_api_url",
          value: "https://slack.com/api",
        }),
      );
      await waitFor(() =>
        expect(getLastSaveBody()).toMatchObject({ type: "http_action" }),
      );
    });

    it("detaches without creating the variables when that's turned off", async () => {
      setup({ detachedAction: DETACHED });

      await detach();
      const dialog = await screen.findByRole("dialog");
      await userEvent.click(
        within(dialog).getByRole("checkbox", {
          name: "Create them with these values",
        }),
      );
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Detach" }),
      );

      await waitFor(() =>
        expect(getLastSaveBody()).toMatchObject({ type: "http_action" }),
      );
      expect(fetchMock.callHistory.called("http-request-env-post")).toBe(false);
    });

    it("can't detach while there are unsaved changes", async () => {
      setup();

      await replaceText(
        await screen.findByRole("textbox", { name: "Channel ID" }),
        "C999",
      );

      expect(
        screen.getByRole("button", { name: "Detach to HTTP request" }),
      ).toBeDisabled();
      expect(
        screen.getByText("Save or discard your changes to detach."),
      ).toBeInTheDocument();
    });
  });

  describe("test", () => {
    it("tests the draft, unsaved edits included, with the template's parameters as the action narrows them", async () => {
      const threadTs = { hidden: true, default: "1700000000.000100" };
      setupTestActionEndpoint(createMockActionTestResult());
      setup({
        action: createMockHttpProviderAction({
          ...POST_UPDATE,
          http_action_provider: {
            ...POST_UPDATE.http_action_provider,
            parameters: { thread_ts: threadTs },
          },
        }),
      });

      await replaceText(
        await screen.findByRole("textbox", { name: "Channel ID" }),
        "C999",
      );
      expect(
        screen.getAllByRole("tab").map((tab) => tab.getAttribute("aria-label")),
      ).toEqual(["Definition", "Test", "Used by"]);
      await userEvent.click(screen.getByRole("tab", { name: "Test" }));
      await userEvent.type(
        await screen.findByRole("textbox", { name: "Text" }),
        "Deployed",
      );
      expect(
        screen.queryByRole("textbox", { name: "Thread Ts" }),
      ).not.toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: /Send/ }));

      await waitFor(() =>
        expect(getLastRequestBody("action-test")).toEqual({
          action: {
            type: "http_action_provider",
            http_action_provider: {
              template: "slack/post_message",
              config: { channel: "C999" },
              parameters: { thread_ts: threadTs },
            },
          },
          parameters: { text: "Deployed" },
        }),
      );
    });

    it("shows a loader instead of the test form until the template loads", async () => {
      setupTestActionEndpoint(createMockActionTestResult());
      setup({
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
        await screen.findByRole("textbox", { name: "Text" }),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: /Send/ })).toBeEnabled();
    });

    it("sends a list parameter whose items the action narrows", async () => {
      setupTestActionEndpoint(createMockActionTestResult());
      setup({
        action: createMockHttpProviderAction({
          ...FILE_TICKET,
          http_action_provider: {
            ...FILE_TICKET.http_action_provider,
            parameters: { labels: { items: { max_length: 10 } } },
          },
        }),
        initialRoute: "/data-studio/http-actions/2/test",
      });

      await userEvent.type(
        await screen.findByRole("textbox", { name: "Labels" }),
        "bug{enter}ui{enter}",
      );
      await userEvent.click(screen.getByRole("button", { name: /Send/ }));

      await waitFor(() =>
        expect(getLastRequestBody("action-test")).toHaveProperty(
          ["parameters", "labels"],
          ["bug", "ui"],
        ),
      );
    });

    it("doesn't test a new action until its required config is set, and says why", async () => {
      setupTestActionEndpoint(createMockActionTestResult());
      setup({
        initialRoute:
          "/data-studio/http-actions/new/template/slack/post_message/test",
      });

      expect(
        await screen.findByText("Channel ID needs a value."),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: /Send/ })).toBeDisabled();
    });
  });

  describe("cache", () => {
    async function findCacheRegion() {
      return screen.findByRole("region", { name: "Cache" });
    }

    function getCacheInput() {
      return within(getRegion("Cache")).getByRole("textbox", {
        name: "Reuse a successful result for",
      });
    }

    it("shows the template's cache and lets the action lower it or turn it off", async () => {
      setup({ action: LIST_TICKETS, providers: [READER_PROVIDER] });

      const cache = await findCacheRegion();
      expect(
        within(cache).getByText("5 minutes, from the template"),
      ).toBeInTheDocument();
      expect(getCacheInput()).toHaveValue("");
      expect(getCacheInput()).toHaveAttribute("placeholder", "300");

      await userEvent.type(getCacheInput(), "301");
      expect(
        within(cache).getByText(
          "Enter a whole number of seconds from 1 to 300.",
        ),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await replaceText(getCacheInput(), "60");
      await save();
      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "listTickets",
          http_action_provider: {
            ...LIST_TICKETS.http_action_provider,
            cache: { ttl_seconds: 60 },
          },
        }),
      );

      await userEvent.click(
        within(cache).getByRole("switch", { name: "Don't cache" }),
      );
      expect(getCacheInput()).toBeDisabled();
      await save();
      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "listTickets",
          http_action_provider: {
            ...LIST_TICKETS.http_action_provider,
            cache: false,
          },
        }),
      );
    });

    it("shows no cache row for a template that doesn't cache", async () => {
      setup({ action: FILE_TICKET });

      expect(
        await screen.findByRole("region", { name: "Config" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("region", { name: "Cache" }),
      ).not.toBeInTheDocument();
    });

    it("opens a template action that lowers the template's cache with its seconds", async () => {
      setup({
        action: createMockHttpProviderAction({
          ...LIST_TICKETS,
          http_action_provider: {
            ...LIST_TICKETS.http_action_provider,
            cache: { ttl_seconds: 60 },
          },
        }),
        providers: [READER_PROVIDER],
      });

      expect(await findCacheRegion()).toBeInTheDocument();
      expect(getCacheInput()).toHaveValue("60");
    });

    it("confirms before turning the cache off for an action an app lists, and saves cache: false", async () => {
      setup({
        action: LIST_TICKETS,
        providers: [READER_PROVIDER],
        apps: [BOARD_APP],
      });

      await userEvent.click(
        within(await findCacheRegion()).getByRole("switch", {
          name: "Don't cache",
        }),
      );
      await save();

      const dialog = await screen.findByRole("dialog");
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Turn off and save" }),
      );

      await waitFor(() =>
        expect(getLastSaveBody()).toEqual({
          name: "listTickets",
          http_action_provider: {
            ...LIST_TICKETS.http_action_provider,
            cache: false,
          },
        }),
      );
    });

    it("offers Clear cache for a template action that caches under a read-only remote sync", async () => {
      setup({
        action: LIST_TICKETS,
        providers: [READER_PROVIDER],
        isRemoteSyncReadOnly: true,
      });

      const cache = await findCacheRegion();
      expect(getCacheInput()).toBeDisabled();
      expect(
        within(cache).getByRole("button", { name: "Clear cache" }),
      ).toBeEnabled();
    });

    it("offers no Clear cache for a template action that doesn't cache", async () => {
      setup({
        action: createMockHttpProviderAction({
          ...LIST_TICKETS,
          http_action_provider: {
            ...LIST_TICKETS.http_action_provider,
            cache: false,
          },
        }),
        providers: [READER_PROVIDER],
      });

      const cache = await findCacheRegion();
      expect(
        within(cache).getByRole("switch", { name: "Don't cache" }),
      ).toBeChecked();
      expect(
        within(cache).queryByRole("button", { name: "Clear cache" }),
      ).not.toBeInTheDocument();
    });

    it("says that a test always calls the upstream for an action that caches", async () => {
      setup({
        action: LIST_TICKETS,
        providers: [READER_PROVIDER],
        initialRoute: `/data-studio/http-actions/${LIST_TICKETS.id}/test`,
      });

      expect(
        await screen.findByText(
          "A test always calls the service, even though the action caches its result.",
        ),
      ).toBeInTheDocument();
    });
  });

  describe("read-only", () => {
    it("disables every input under a read-only remote sync, with no detach, create or save", async () => {
      setup({ action: FILE_TICKET, isRemoteSyncReadOnly: true });

      expect(await screen.findByText("Managed in git")).toBeInTheDocument();
      await screen.findByDisplayValue(
        "{{env.tracker_api_url}}/projects/web/tickets",
      );
      const textboxes = screen.getAllByRole("textbox");
      expect(textboxes.length).toBeGreaterThan(0);
      textboxes.forEach((input) => expect(input).toBeDisabled());
      screen
        .getAllByRole("switch")
        .forEach((input) => expect(input).toBeDisabled());
      expect(
        screen.queryByRole("button", { name: "Detach to HTTP request" }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Create secret" }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Use another variable" }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });
  });
});
